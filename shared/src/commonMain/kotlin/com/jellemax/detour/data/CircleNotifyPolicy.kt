package com.jellemax.detour.data

/**
 * Decides which caught-up circle arrivals are worth raising as a
 * notification, and which circles currently want delivery at all. The
 * wording of a notification was already shared ([PlaceEvent.notificationText],
 * [catchUpSummaryText] above) - this is the policy half, which Android and
 * iOS previously decided independently. Extracted from Android's
 * `PlaceNotifications.planCatchUp`, which was already a pure planner taking
 * `nowMs` as a parameter; iOS's `CircleNotifications.runCatchUpSweep`
 * hand-rolled the same three filters inline.
 */
object CircleNotifyPolicy {

    /** A caught-up transition older than this is stale history, not news -
     *  an "earlier today" scale, well past the couple of minutes circles
     *  normally sync on. */
    const val STALE_AFTER_MS = 3 * 60 * 60_000L

    /** Individual pings one catch-up batch may raise before the rest
     *  collapse into a single summary notification instead. */
    const val NOTIFY_CAP = 5

    /** How far behind the last-seen marker a catch-up re-fetches. `tsMs` is
     *  the *mover's* device clock and rows commit in POST order, not stamp
     *  order, so an event stamped just before the marker can land after a
     *  sweep already passed it (#1143). Re-reading this window - and
     *  deduping by [deliveryKey] - catches it. A mover whose clock runs slow
     *  by more than this is still lost; only a server-assigned cursor fixes
     *  that. */
    const val OVERLAP_MS = 5 * 60_000L

    /**
     * Per-circle delivery state: [markerMs], the high-water mark catch-up
     * fetches from (minus [OVERLAP_MS]), and [notifiedKeys], the
     * [deliveryKey]s already handled inside that overlap window.
     */
    data class DeliveryCursor(val markerMs: Long, val notifiedKeys: Set<String>)

    /** Identifies one transition across both delivery paths. Not the server
     *  id: a live relay frame carries a blank one. */
    fun deliveryKey(e: PlaceEvent): String = "${e.riderId.value}|${e.placeId}|${e.kind}|${e.tsMs}"

    /** The exclusive `since` to fetch from - the marker, widened by [OVERLAP_MS]. */
    fun fetchSinceMs(cursor: DeliveryCursor): Long = (cursor.markerMs - OVERLAP_MS).coerceAtLeast(0L)

    /** [events] minus anything already handled, live or by an earlier catch-up. */
    fun unseen(events: List<PlaceEvent>, cursor: DeliveryCursor): List<PlaceEvent> =
        events.filter { deliveryKey(it) !in cursor.notifiedKeys }.distinctBy(::deliveryKey)

    /**
     * Records [handled] and moves the marker forward to their newest stamp -
     * capped at [nowMs], so one phone with a fast clock cannot hide everyone
     * else's events until real time catches up, and never backwards, so a late
     * live frame cannot drag the marker into ground already swept. Keys older
     * than the overlap window are pruned: [fetchSinceMs] never returns them
     * again, so they cannot recur.
     */
    fun advance(cursor: DeliveryCursor, handled: List<PlaceEvent>, nowMs: Long): DeliveryCursor {
        val newest = handled.maxOfOrNull { it.tsMs } ?: return cursor
        val marker = maxOf(cursor.markerMs, minOf(newest, nowMs))
        val floor = marker - OVERLAP_MS
        val keys = (cursor.notifiedKeys + handled.map(::deliveryKey)).filterTo(mutableSetOf()) {
            (it.substringAfterLast('|').toLongOrNull() ?: Long.MIN_VALUE) >= floor
        }
        return DeliveryCursor(marker, keys)
    }

    data class CatchUpPlan(val individual: List<PlaceEvent>, val collapsedCount: Int)

    /**
     * Turns raw catch-up events into what's worth surfacing: never the
     * caller's own transitions (`GET /circles/{id}/events` returns those by
     * design - see [CircleEvents]'s doc - but a user does not need telling
     * where they themselves went), nothing older than [staleAfterMs], and at
     * most [cap] individual notifications - a phone back from a week
     * offline must not detonate into fifty pings. Anything past the cap is
     * dropped from [CatchUpPlan.individual] but still counted in
     * [CatchUpPlan.collapsedCount] rather than vanishing without a trace.
     *
     * [CatchUpPlan.individual] is newest-first, and that is the **selection**
     * order - which [cap] events survive - not the order they are delivered
     * in: when only a handful can be shown, the most recent arrivals are the
     * ones still worth knowing about right now.
     *
     * **Delivery iterates it in reverse, on both platforms** -
     * `CircleNotifyService.catchUp` (app/.../notif) and
     * `CircleNotifications.runCatchUpSweep` (iosApp/Detour). Neither tray
     * sorts what it is given: `PlaceNotifications.show` sets no `setWhen`, no
     * group and no sort key, and iOS's `UNNotificationRequest`s carry none
     * either, so both shades rank by post time and whatever was posted
     * *last* sits on top. Posting this list as-is would therefore bury the
     * newest arrival under four older ones - the exact opposite of why it is
     * selected newest-first. Reversing at the two delivery sites is what
     * makes both trays read newest-on-top.
     */
    fun planCatchUp(
        events: List<PlaceEvent>,
        myId: RiderId,
        nowMs: Long,
        staleAfterMs: Long = STALE_AFTER_MS,
        cap: Int = NOTIFY_CAP,
    ): CatchUpPlan {
        // `it.riderId != myId` below is the self-filter, and a blank myId
        // would fail it *open*: nothing in `events` equals a blank id, so
        // nothing gets filtered and a rider is told about their own
        // arrivals and departures - the exact defect this codebase already
        // shipped once with handle-based comparisons and fixed. "I do not
        // know who I am yet" is never a reason to notify someone about
        // themselves, so an unresolved id gets no plan at all rather than an
        // unfiltered one.
        if (myId.value.isBlank()) return CatchUpPlan(emptyList(), 0)
        val relevant = events
            .filter { it.riderId != myId }
            .filter { nowMs - it.tsMs <= staleAfterMs }
            .sortedByDescending { it.tsMs }
        if (relevant.size <= cap) return CatchUpPlan(relevant, 0)
        return CatchUpPlan(relevant.take(cap), relevant.size - cap)
    }

    /**
     * Circles that currently want catch-up/live delivery: accepted
     * membership, plus this device's own per-circle toggle. Both platforms
     * compute this today - Android in `CircleNotifyService.refreshNotifyCircles`,
     * iOS inline in `runCatchUpSweep`.
     *
     * [notifyArrivals] defaults to [Settings.notifyArrivals], which itself
     * defaults to **on** for a key nobody has ever written - see its own doc.
     * That means this filter can never exclude a circle nobody has touched;
     * only an explicit opt-out does. Taken as a parameter, rather than this
     * function calling [Settings] directly, so it stays callable from
     * `commonTest` with a literal lambda - [Settings.notifyArrivals] reads a
     * platform key-value store that needs `Settings.init()` (and, on
     * Android, a real `Context`) to have run first, neither of which a unit
     * test can provide.
     */
    fun circlesWantingDelivery(
        circles: List<Group>,
        notifyArrivals: (String) -> Boolean = Settings::notifyArrivals,
    ): Set<String> =
        circles.filter { it.status == "accepted" && notifyArrivals(it.id) }
            .map { it.id }
            .toSet()
}
