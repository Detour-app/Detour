package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a social store is left with when its caller's coroutine is cancelled mid-request (#1297):
 * leaving a screen cancels the request, and the store is a singleton, so whatever the request
 * set has to be ended there or the next screen opens with its buttons disabled.
 *
 * Reducers only, like [StoresTest]: `Http` has no seam to cancel a real request through.
 */
class StoreCancellationTest {

    private val loadedAt = 1_700_000_000_000L

    /** Inside [SOCIAL_TTL_MS] of [loadedAt], so only the cancellation can make a list stale. */
    private val backAt = loadedAt + 5_000L

    private fun group(kind: String) =
        Group(id = "g1", name = "Sunday", kind = kind, status = "accepted", members = emptyList())

    private fun friends() = FriendsState().loaded(
        FriendLists(friends = listOf(RiderRef(RiderId("ada"), "ada")), incoming = emptyList(), outgoing = emptyList()),
        leaderboard = emptyList(),
        nowMs = loadedAt,
    )

    private fun circles() = CirclesState(selectedId = "g1").loaded(listOf(group("circle")), nowMs = loadedAt)

    private fun convoys() = ConvoysState().loaded(listOf(group("convoy")), nowMs = loadedAt)

    private fun rides() = PlannedRidesState().loaded(emptyList(), nowMs = loadedAt)

    // --- FriendsStore -----------------------------------------------------

    @Test
    fun aCancelledFriendsRequestEndsBusyAndKeepsTheListButMakesItStale() {
        for (running in listOf(friends().starting(), friends().actionStarting())) {
            val s = running.cancelled()
            assertFalse(s.busy, "Accept, Decline and Remove stayed disabled after leaving mid-request")
            assertNull(s.inlineError)
            assertEquals(friends().lists, s.lists)
            assertTrue(isStale(s.loadedAtMs, backAt))
        }
    }

    @Test
    fun aFriendsCancelFromAnEarlierSessionChangesNothing() {
        val current = friends().starting()
        assertSame(current, current.commitIfCurrent(epoch = 1, currentEpoch = 2, result = current.cancelled()))
    }

    // --- CirclesStore -----------------------------------------------------

    @Test
    fun aCancelledCirclesRequestEndsBusyAndKeepsTheListButMakesItStale() {
        for (running in listOf(circles().starting(), circles().actionStarting())) {
            val s = running.cancelled()
            assertFalse(s.busy, "Sharing, Invite and Leave stayed disabled after leaving mid-request")
            assertNull(s.inlineError)
            assertEquals(circles().circles, s.circles)
            assertEquals("g1", s.selectedId)
            assertTrue(isStale(s.loadedAtMs, backAt))
        }
    }

    /** The two busy flags are independent: a cancelled list request does not own the detail's. */
    @Test
    fun aCancelledCirclesRequestLeavesARunningDetailBusy() {
        assertTrue(circles().starting().detailStarting().cancelled().detailBusy)
    }

    @Test
    fun aCirclesCancelFromAnEarlierSessionChangesNothing() {
        val current = circles().starting().detailStarting()
        assertSame(current, current.commitIfCurrent(epoch = 1, currentEpoch = 2, result = current.cancelled()))
        assertSame(
            current,
            current.commitIfCurrent(epoch = 1, currentEpoch = 2, result = current.detailCancelled("g1")),
        )
    }

    @Test
    fun aCancelledDetailRequestEndsOnlyTheDetailBusy() {
        val s = circles().starting().detailActionStarting().detailCancelled("g1")
        assertFalse(s.detailBusy, "the detail's buttons stayed disabled after leaving mid-request")
        assertNull(s.detailInlineError)
        assertTrue(s.busy)
        assertEquals(circles().circles, s.circles)
    }

    /** That circle's own load has set the flag again and is still running. */
    @Test
    fun aCancelledDetailRequestLeavesAnotherCirclesDetailBusy() {
        val movedOn = circles().selecting("g2").detailStarting()
        assertSame(movedOn, movedOn.detailCancelled("g1"))
    }

    @Test
    fun aCancelledDetailRequestEndsBusyWhenNoCircleIsOpenAnyMore() {
        assertFalse(circles().detailActionStarting().selecting(null).detailCancelled("g1").detailBusy)
    }

    // --- ConvoysStore -----------------------------------------------------

    @Test
    fun aCancelledConvoysRequestEndsBusyAndKeepsTheListButMakesItStale() {
        for (running in listOf(convoys().starting(), convoys().actionStarting())) {
            val s = running.cancelled()
            assertFalse(s.busy, "the convoy buttons stayed disabled after leaving mid-request")
            assertNull(s.inlineError)
            assertEquals(convoys().convoys, s.convoys)
            assertTrue(isStale(s.loadedAtMs, backAt))
        }
    }

    /** The background self-heal never set busy, so a cancel of it must not end a request that did. */
    @Test
    fun aCancelledQuietConvoyLoadChangesNothing() {
        val running = convoys().starting()
        assertSame(running, running.cancelledQuietly())
    }

    @Test
    fun aConvoysCancelFromAnEarlierSessionChangesNothing() {
        val current = convoys().starting()
        assertSame(current, current.commitIfCurrent(epoch = 1, currentEpoch = 2, result = current.cancelled()))
    }

    // --- PlannedRidesStore ------------------------------------------------

    @Test
    fun aCancelledPlannedRidesRequestEndsBusyAndKeepsTheListButMakesItStale() {
        for (running in listOf(rides().starting(), rides().actionStarting())) {
            val s = running.cancelled()
            assertFalse(s.busy, "every action on the ride stayed disabled after leaving mid-request")
            assertNull(s.loadError)
            assertNull(s.actionError)
            assertEquals(rides().rides, s.rides)
            assertTrue(isStale(s.loadedAtMs, backAt))
        }
    }

    @Test
    fun aPlannedRidesCancelFromAnEarlierSessionChangesNothing() {
        val current = rides().starting()
        assertSame(current, current.commitIfCurrent(epoch = 1, currentEpoch = 2, result = current.cancelled()))
    }

    // --- the stamp --------------------------------------------------------

    /** Circles and Convoys read a null stamp as "never loaded" and show a spinner or a load error
     *  in place of the list, so a cancel may neither null a stamp nor invent one. */
    @Test
    fun aCancelKeepsLoadedAndNeverLoadedApart() {
        assertEquals(0L, circles().cancelled().loadedAtMs)
        assertEquals(0L, convoys().cancelled().loadedAtMs)
        assertNull(CirclesState().starting().cancelled().loadedAtMs)
        assertNull(ConvoysState().starting().cancelled().loadedAtMs)
        assertNull(FriendsState().starting().cancelled().loadedAtMs)
        assertNull(PlannedRidesState().starting().cancelled().loadedAtMs)
    }
}
