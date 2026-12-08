package com.jellemax.detour.audio

import android.Manifest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.annotation.RequiresPermission
import com.jellemax.detour.data.RiderId
import com.jellemax.detour.net.ConvoyLiveClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

/** The mic's buffer, in 20 ms frames. */
private const val RECORD_BUFFER_FRAMES = 4

/** How long [PushToTalk.stopTalking] waits for the mic thread to finish. */
private const val RECORD_JOIN_MS = 500L

private const val TAG = "PushToTalk"

/**
 * Push-to-talk over [ConvoyLiveClient]'s binary voice frames (BACKEND_SPEC
 * §11.3): the mic is encoded to Opus with [OpusEncoder], one packet per 20 ms,
 * and each peer's packets are decoded and played by their own [VoicePlayer].
 * Batching packets into frames, and the flush on release, is the shared
 * relay's job. Behind `Features.pushToTalk`; [canTalk] gates the talk button
 * and the mic prompt on top of it.
 *
 * `VOICE_COMMUNICATION`/`USAGE_VOICE_COMMUNICATION` plus
 * `MODE_IN_COMMUNICATION` get hardware echo cancellation so playback doesn't
 * loop back into the mic. That mode, the speaker route and audio focus are a
 * [CommsAudioRoute] held through a [CommsAudioGate] only while someone is
 * talking or a burst is playing out, so the rider's music ducks per burst
 * instead of pausing for the whole convoy.
 */
object PushToTalk {

    /** Whether this device can encode Opus: from API 29. A rider without it
     *  still hears everyone else. Cached: the codec list does not change. */
    private val encoderAvailable by lazy { opusEncoderFormat() != null }

    fun canTalk(): Boolean = encoderAvailable

    /** One press's open mic. [running] is per capture, not global, so a
     *  superseded capture's thread winds down even while the next one runs. */
    private class Capture(val token: Long, val record: AudioRecord) {
        @Volatile var running = true
        var thread: Thread? = null
    }

    private val gate = TalkGate()

    /** The live capture; read and written only inside [gate]'s lock. */
    private var capture: Capture? = null

    private var playbackJob: Job? = null

    /** Communication audio for the convoy session, from [startPlayback] to
     *  [stopPlayback]; `null` outside one (the debug loopback). */
    @Volatile private var commsAudio: CommsAudioGate? = null
    private val players = HashMap<RiderId, VoicePlayer>()

    /** Records that the button went down and returns the press's token.
     *  Cheap: call it on the gesture's thread, before handing [startTalking]
     *  and [stopTalking] to background jobs that may run in either order. */
    fun press(): Long = gate.press()

    /** Opens the mic and streams it for press [token], unless that press was
     *  released (or superseded) before the mic finished opening. */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun startTalking(token: Long) {
        startCapture(token, onStart = ConvoyLiveClient::sendPttStart, sink = ConvoyLiveClient::sendVoicePacket)
    }

    /** Ends press [token]; `null` ends whatever press is current (the screen
     *  going away). Sends `ptt_end` only if a mic was actually streaming. */
    fun stopTalking(token: Long? = null) {
        if (stopCapture(token)) ConvoyLiveClient.sendPttEnd()
    }

    /**
     * Opens the mic and an [OpusEncoder] for press [token] and, if the press
     * is still held once they are open, calls [onStart] and hands every 20 ms
     * packet to [sink] on the mic thread until [stopCapture]. `false` when the
     * press was already released, or the encoder or mic would not open.
     * Separate from [startTalking] so the debug loopback can route packets
     * somewhere other than the relay.
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    internal fun startCapture(token: Long, onStart: () -> Unit, sink: (ByteArray) -> Unit): Boolean {
        if (!gate.isWanted(token)) return false
        // Before the mic opens: VOICE_COMMUNICATION's echo canceller needs
        // MODE_IN_COMMUNICATION already in place.
        commsAudio?.setLocalTalking(true)
        val encoder = OpusEncoder.create()
        val record = encoder?.let { openRecord(it.sampleRate) }
        if (encoder == null || record == null) {
            encoder?.release()
            syncLocalTalking()
            return false
        }
        val frameBytes = opusFrameBytes(encoder.sampleRate)
        val live = gate.commitIfWanted(token) {
            // A newer press superseding one whose stop hasn't run yet.
            capture?.let {
                it.running = false
                runCatching { it.record.stop() }
            }
            val c = Capture(token, record)
            capture = c
            record.startRecording()
            onStart()
            c.thread = thread(name = "ptt-record") { captureLoop(c, encoder, frameBytes, sink) }
            c
        }
        if (live == null) {
            // Released while the mic was opening: never went live.
            record.release()
            encoder.release()
        }
        syncLocalTalking()
        return live != null
    }

    private fun captureLoop(c: Capture, encoder: OpusEncoder, frameBytes: Int, sink: (ByteArray) -> Unit) {
        val buf = ByteArray(frameBytes)
        try {
            while (c.running) {
                val read = c.record.read(buf, 0, buf.size)
                if (read > 0) encoder.encode(buf, read, sink)
            }
        } catch (e: IllegalStateException) {
            // inline: an encoder error ends this press; the button's
            // release still sends ptt_end through stopTalking.
            Log.w(TAG, "capture ended: ${e.javaClass.simpleName}")
        } finally {
            runCatching { c.record.stop() }
            c.record.release()
            encoder.release()
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun openRecord(rate: Int): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, opusFrameBytes(rate) * RECORD_BUFFER_FRAMES),
            )
        } catch (e: IllegalArgumentException) {
            // inline: a rate or buffer this mic refuses; the press does nothing.
            Log.w(TAG, "mic refused: ${e.javaClass.simpleName}")
            return null
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return null
        }
        return record
    }

    /** Releases press [token] (`null`: any) and ends its capture if one is
     *  live; `false` if none was. */
    internal fun stopCapture(token: Long?): Boolean {
        val c = gate.locked {
            gate.release(token)
            val current = capture
            if (current == null || (token != null && current.token != token)) {
                null
            } else {
                capture = null
                current.running = false
                current
            }
        } ?: return false
        // Unblocks a read() the record thread may currently be parked in -
        // AudioRecord.stop() is safe to call from another thread and causes
        // a pending read() to return promptly, so the join below is a
        // formality rather than a real wait against the cap.
        runCatching { c.record.stop() }
        c.thread?.join(RECORD_JOIN_MS)
        syncLocalTalking()
        return true
    }

    /** Tells [commsAudio] whether a capture is live: a stop or failed start
     *  for one press must not drop the mode under another press's mic. Under
     *  [gate]'s lock, so two presses' updates can't land out of order. */
    private fun syncLocalTalking() {
        val comms = commsAudio ?: return
        gate.locked { comms.setLocalTalking(capture != null) }
    }

    /** Starts playing back everyone else's PTT audio in [scope]; call once
     *  per convoy session (from the foreground service), not per press.
     *  [route] is taken only while voice is happening, per [CommsAudioGate]. */
    internal fun startPlayback(scope: CoroutineScope, route: CommsAudioRoute) {
        if (playbackJob != null) return
        commsAudio = CommsAudioGate(
            acquire = route::acquire,
            release = route::release,
            schedule = { delayMs, block ->
                scope.launch {
                    delay(delayMs)
                    block()
                }
            },
        )
        playbackJob = scope.launch(Dispatchers.Default) {
            val session = this
            launch {
                // A talker leaving `talking` (ptt_end) plays out what is
                // queued and releases; only a real departure counts, not a
                // talker whose frames beat their ptt_start here.
                var before = emptySet<RiderId>()
                ConvoyLiveClient.talking.collect { now ->
                    val left = before - now
                    before = now
                    commsAudio?.setPeersTalking(now.isNotEmpty())
                    synchronized(players) { left.mapNotNull { players[it] } }.forEach { it.finish() }
                }
            }
            ConvoyLiveClient.voicePackets.collect { voice ->
                // offer() never blocks (the queue drops its oldest frame), so
                // one slow talker's AudioTrack can't hold this collector up.
                if (!playerFor(session, voice.riderId).offer(voice.packets)) {
                    playerFor(session, voice.riderId, replaceFinished = true).offer(voice.packets)
                }
            }
        }
    }

    fun stopPlayback() {
        val job = playbackJob
        playbackJob = null
        val snapshot = synchronized(players) {
            val list = players.values.toList()
            players.clear()
            list
        }
        // AudioTrack.write() in MODE_STREAM blocks when its buffer is full,
        // and coroutine cancellation can't interrupt a blocking JNI call.
        // interrupt() stop()s each track, which returns any pending write();
        // each player then releases its own track on its own thread once
        // cancellation reaches it, never concurrently with a write.
        snapshot.forEach { it.interrupt() }
        job?.cancel()
        commsAudio?.close()
        commsAudio = null
    }

    private fun playerFor(scope: CoroutineScope, riderId: RiderId, replaceFinished: Boolean = false): VoicePlayer =
        synchronized(players) {
            if (replaceFinished) players.remove(riderId)
            players.getOrPut(riderId) {
                // Counted before the player opens its AudioTrack, so the
                // route is in place for a burst whose frames beat ptt_start.
                val comms = commsAudio
                comms?.playerStarted()
                VoicePlayer(scope) { done ->
                    synchronized(players) { players.remove(riderId, done) }
                    comms?.playerDone()
                }
            }
        }
}
