package com.jellemax.detour.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A talker silent this long is done: their decoder and track are released,
 *  and their next packet starts a fresh pair. */
private const val IDLE_RELEASE_MS = 2_000L

/** Voice frames (100 ms each) queued per talker before the oldest is
 *  dropped: a slow track loses audio instead of backing up the relay's
 *  shared `voicePackets` flow. */
private const val QUEUED_FRAMES = 8

/** The track's buffer, in 20 ms frames' worth of PCM. */
private const val TRACK_BUFFER_FRAMES = 4

/** Longest wait for a closed talker's last audio to leave the track. */
private const val PLAYOUT_CAP_MS = 1_000L
private const val PLAYOUT_POLL_MS = 20L
private const val TAG = "VoicePlayer"

/**
 * One talker's playback: an [OpusDecoder] and an [AudioTrack] on their own IO
 * thread, fed through a bounded queue. Lives from that talker's first packet
 * until they stop talking ([finish]), go quiet for [IDLE_RELEASE_MS], or the
 * convoy session ends ([interrupt] plus cancelling [scope]). It releases its
 * own codec and track on the way out, always on its own thread, so no release
 * can race an `AudioTrack.write` in flight. [onDone] runs once, after that
 * release: [PushToTalk] uses it to count the player out of its
 * [CommsAudioGate]. A session cancelled before the player's coroutine starts
 * skips it; the gate is closed with the session then.
 */
internal class VoicePlayer(scope: CoroutineScope, private val onDone: (VoicePlayer) -> Unit) {

    private val queue = Channel<List<ByteArray>>(QUEUED_FRAMES, BufferOverflow.DROP_OLDEST)

    @Volatile private var track: AudioTrack? = null

    init {
        scope.launch(Dispatchers.IO) { play() }
    }

    /** Queues one frame's packets, in order; `false` once this player has
     *  finished and the caller needs a new one. */
    fun offer(packets: List<ByteArray>): Boolean = queue.trySend(packets).isSuccess

    /** Plays what is queued, then releases. */
    fun finish() {
        queue.close()
    }

    /** Stops the track now, which returns a `write` blocked on a full buffer;
     *  the session's scope cancellation does the rest. */
    fun interrupt() {
        track?.let { runCatching { it.stop() } }
    }

    private suspend fun play() {
        val decoder = OpusDecoder.create()
        var writtenFrames = 0L
        val write: (ByteArray) -> Unit = { pcm ->
            val out = track ?: openTrack(decoder?.sampleRate ?: OpusHeader.DECODE_SAMPLE_RATE).also { track = it }
            val written = out.write(pcm, 0, pcm.size)
            if (written > 0) writtenFrames += written / BYTES_PER_SAMPLE
        }
        try {
            if (decoder == null) return
            while (true) {
                val packets = withTimeoutOrNull(IDLE_RELEASE_MS) { queue.receiveCatching().getOrNull() } ?: break
                packets.forEach { decoder.decode(it, write) }
            }
            // Closed now, not in finally: a frame offered during the playout
            // below must get `false` and a fresh player, not vanish here.
            queue.close()
            decoder.drainToEnd(write)
            awaitPlayout(writtenFrames)
        } catch (e: CancellationException) {
            // Session over: CancellationException is an IllegalStateException,
            // so it has to pass through before the catch below swallows it.
            throw e
        } catch (e: IllegalStateException) {
            // inline: a codec or track error (MediaCodec.CodecException is one)
            // ends this talker's burst; their next packet opens a fresh pair.
            Log.w(TAG, "voice playback ended: ${e.javaClass.simpleName}")
        } catch (e: UnsupportedOperationException) {
            // inline: AudioTrack.Builder refused the format; same outcome.
            Log.w(TAG, "voice playback ended: ${e.javaClass.simpleName}")
        } finally {
            queue.close()
            track?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            decoder?.release()
            onDone(this)
        }
    }

    /** `release()` cuts a track off mid-buffer; wait (bounded) until the
     *  head has played everything written. */
    private suspend fun awaitPlayout(writtenFrames: Long) {
        val out = track ?: return
        val deadline = System.currentTimeMillis() + PLAYOUT_CAP_MS
        while (out.playbackHeadPosition.toLong() and 0xFFFF_FFFFL < writtenFrames &&
            System.currentTimeMillis() < deadline
        ) {
            delay(PLAYOUT_POLL_MS)
        }
    }

    private fun openTrack(sampleRate: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuf, opusFrameBytes(sampleRate) * TRACK_BUFFER_FRAMES))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply { play() }
    }
}
