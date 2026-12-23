package com.jellemax.detour.drive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** The [MutableStateFlow] overload of [TrafficBudget.grant] (#1261): the
 *  phone's and the head unit's traffic loops spend from one counter at once,
 *  and neither may lose the other's count or overshoot the cap. */
class TrafficBudgetConcurrencyTest {

    private val now = 1_750_000_000_000L

    @Test
    fun concurrentSpendersNearTheCapNeverExceedTheFreeTier() = runBlocking {
        val start = TrafficBudget.FREE_TIER - 50
        val usage = MutableStateFlow(TrafficBudget.Usage(TrafficBudget.monthOf(now), start))

        val granted = (1..200).map {
            async(Dispatchers.Default) { TrafficBudget.grant(usage, 1, now, unlimited = false).first }
        }.awaitAll().sum()

        assertEquals(50, granted, "concurrent spenders were granted past the free tier")
        assertEquals(TrafficBudget.FREE_TIER, usage.value.count, "a concurrent spend lost its count")
    }

    @Test
    fun concurrentUnlimitedSpendersKeepEveryCount() = runBlocking {
        val usage = MutableStateFlow(TrafficBudget.Usage(TrafficBudget.monthOf(now), 0))

        val granted = (1..500).map {
            async(Dispatchers.Default) { TrafficBudget.grant(usage, 2, now, unlimited = true).first }
        }.awaitAll().sum()

        assertEquals(1_000, granted, "an unlimited spender was refused")
        assertEquals(1_000, usage.value.count, "a concurrent spend lost its count")
    }
}
