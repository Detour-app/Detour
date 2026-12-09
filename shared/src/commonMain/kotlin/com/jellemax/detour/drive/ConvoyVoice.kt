package com.jellemax.detour.drive

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.getAndUpdate

/** Five 20 ms Opus packets: 100 ms of audio per binary frame. One frame per
 *  packet would pay the 17-byte header and a WebSocket frame fifty times a
 *  second. */
private const val VOICE_PACKETS_PER_FRAME = 5

/**
 * Push-to-talk's binary side of one [ConvoyRelay]: batching this device's
 * Opus packets into voice frames, and filtering the frames that arrive.
 *
 * Owned by [ConvoyRelay], which is the only caller and supplies the convoy id
 * on every call. It lives in its own file because it changes with the voice
 * feature, not with the socket loop (boundaries.md §8.2, test 2), the same
 * reason as [ConvoyBreakRegroup]. [send] writes one finished frame to
 * whatever socket is live.
 */
internal class ConvoyVoice(private val send: (ByteArray) -> Unit) {

    private val _packets = MutableSharedFlow<IncomingVoice>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val packets: SharedFlow<IncomingVoice> = _packets

    /** Packets queued for the next frame. Swapped whole with compareAndSet
     *  rather than locked: commonMain has no lock, and the mic thread and
     *  the thread that ends a press both touch it. */
    private val pending = MutableStateFlow<List<ByteArray>>(emptyList())

    /** Emits [bytes] to [packets] if it parses and names [convoyId]. A frame
     *  for another group can only be in flight from a convoy just left, and
     *  playing it would put a stranger's voice in this one. */
    fun accept(bytes: ByteArray, convoyId: String?) {
        val voice = RelayProtocol.parseVoiceFrame(bytes) ?: return
        if (convoyId != null && voice.groupId.equals(convoyId, ignoreCase = true)) _packets.tryEmit(voice)
    }

    /**
     * Queues [packet] for convoy [groupId] and sends a frame every
     * [VOICE_PACKETS_PER_FRAME] packets. A packet that would push the batch
     * past [RelayProtocol.MAX_VOICE_FRAME_BYTES] sends what is queued first and
     * starts the next batch. An empty packet, or one too big for any frame,
     * is dropped: the relay would drop the whole frame for it.
     */
    fun queue(groupId: String, packet: ByteArray) {
        if (packet.isEmpty() || !fits(listOf(packet))) return
        while (true) {
            val queued = pending.value
            val grown = queued + listOf(packet)
            val (out, keep) = when {
                !fits(grown) -> queued to listOf(packet)
                grown.size == VOICE_PACKETS_PER_FRAME -> grown to emptyList()
                else -> emptyList<ByteArray>() to grown
            }
            if (pending.compareAndSet(queued, keep)) {
                if (out.isNotEmpty()) sendFrame(groupId, out)
                return
            }
        }
    }

    /** Sends whatever is queued (1-4 packets) as one frame; nothing when
     *  nothing is queued, never an empty frame. */
    fun flush(groupId: String) {
        val leftovers = pending.getAndUpdate { emptyList() }
        if (leftovers.isNotEmpty()) sendFrame(groupId, leftovers)
    }

    /** Drops the queue unsent: a new press, a reconnect, or leaving. */
    fun clear() {
        pending.value = emptyList()
    }

    private fun fits(packets: List<ByteArray>) =
        RelayProtocol.voiceFrameBytes(packets) <= RelayProtocol.MAX_VOICE_FRAME_BYTES

    private fun sendFrame(groupId: String, packets: List<ByteArray>) {
        RelayProtocol.buildVoiceFrame(groupId, packets)?.let(send)
    }
}
