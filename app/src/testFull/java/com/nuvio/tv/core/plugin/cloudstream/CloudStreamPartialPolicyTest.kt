package com.nuvio.tv.core.plugin.cloudstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudStreamPartialPolicyTest {
    @Test fun earlyLinksAppearBeforeProviderCompletion() {
        val arrivals = listOf(2, 4, 7, 10, 20, 30, 40, 50)
        val old = arrivals.filterIndexed { i, _ -> i == 0 }
        val improved = arrivals.filterIndexed { i, _ -> shouldPublishCloudStreamPartial(i + 1) }
        assertEquals(listOf(2), old)
        assertEquals(listOf(2, 4, 7, 50), improved)
        // At seven seconds, three links are visible instead of one.
        assertEquals(3, improved.count { it <= 7 })
        assertEquals(1, old.count { it <= 7 })
    }
    @Test fun manyLinksDoNotCauseUnboundedUiUpdates() {
        val updates = (1..150).filter(::shouldPublishCloudStreamPartial)
        assertEquals(listOf(1, 2, 3, 8), updates.take(4))
        assertTrue(updates.size <= 22)
    }
}
