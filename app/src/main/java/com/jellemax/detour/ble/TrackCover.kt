package com.jellemax.detour.ble

/**
 * The playing track's cover, encoded, and whether that track still needs one (#1288). Key and
 * cover live together, so forgetting the cover always means asking for it again.
 *
 * Not thread-safe: [BleNavServer] guards it with its link lock.
 *
 * In `app/` because only Android has an external display link and can read another app's media session.
 */
internal class TrackCover {
    private var trackKey: String? = null
    /** Whether [trackKey]'s cover was handled: stored, or found impossible to encode. */
    private var settled = false

    /** What a newly subscribed display is sent, null while there is nothing right to send. */
    var jpeg: ByteArray? = null
        private set

    /** Call on every tick: a changed [key] drops the old track's cover. True until [store]. */
    fun needsCover(key: String): Boolean {
        if (key != trackKey) {
            clear()
            trackKey = key
        }
        return !settled
    }

    /** Settles [key]; [encoded] is null when its cover can't be encoded. Returns whether there is a
     *  cover to send, which there isn't if the track changed or was cleared during the encode. */
    fun store(key: String, encoded: ByteArray?): Boolean {
        if (key != trackKey) return false
        settled = true
        jpeg = encoded
        return encoded != null
    }

    fun clear() {
        trackKey = null
        settled = false
        jpeg = null
    }
}
