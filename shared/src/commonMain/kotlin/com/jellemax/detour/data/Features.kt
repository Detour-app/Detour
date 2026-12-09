package com.jellemax.detour.data

/**
 * Features that have no server behind them right now.
 *
 * The backend was rebuilt (`backend/`) and identity moved to the realm. The live
 * relay went with it and is back, so [liveRelay] is on again, and voice is back
 * as Opus over binary frames ([pushToTalk]).
 *
 * The file stays because the shape is worth keeping: a button that silently does
 * nothing reads as a bug, while "temporarily disabled" reads as a plan. Both apps
 * read these, so neither can quietly disagree with the other about what works.
 *
 * Compiled, so no server can change them; a feature switched on from the backend is a
 * [FeatureFlags] flag instead.
 */
object Features {

    /**
     * Convoy live location, the shared destination vote and live arrival
     * notifications. All three ride one WebSocket, per rider rather than per
     * group.
     *
     * Push-to-talk is deliberately *not* covered by this flag: it needs a
     * codec the device may lack and a server that relays voice, so it has its
     * own. See [pushToTalk].
     *
     * Plain vals rather than `const`: a const in a Kotlin object is exported to
     * Swift as a class member, an ordinary val as a property on `Features.shared`
     * — and the second is what reads the same on both sides of the boundary.
     */
    val liveRelay = true

    /**
     * Push-to-talk: Opus packets over the relay's binary frames (BACKEND_SPEC
     * §11.3), convoy only. On for Android, where the talk button and its mic
     * prompt also need the remote [Flag.CONVOY_PTT] (off by default) and a
     * device that can encode Opus (API 29+); a rider without either still
     * hears the others. iOS has no voice path yet and does not read this.
     */
    val pushToTalk = true

    /** Shown wherever one of those controls used to be. */
    val liveRelayNotice = "Feature is temporarily disabled"

    /** The sentence under it, for the one screen that has room to explain. */
    val liveRelayReason =
        "Live location, push-to-talk and arrival alerts need the relay, which is " +
            "being rebuilt along with the rest of the server. Everything else — " +
            "sync, friends, circles, shared places — works."
}
