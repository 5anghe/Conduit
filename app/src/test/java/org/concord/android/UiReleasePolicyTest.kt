package org.concord.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiReleasePolicyTest {
    @Test
    fun onlyTheLastStoppedRootStartsTheGracePeriod() {
        val policy = UiReleasePolicy<String>()
        policy.opened("first")
        policy.opened("second")
        policy.stopped("first", 300)
        assertNull(policy.releaseDelay(15_300))

        policy.stopped("second", 20_000)
        assertEquals(1L, policy.releaseDelay(34_999))
        assertEquals(0L, policy.releaseDelay(35_000))
        assertEquals(0L, policy.releaseDelay(35_001))
    }

    @Test
    fun openingAtTheDeadlineInvalidatesAnOldReleaseAndStartsFresh() {
        val policy = UiReleasePolicy<String>()
        policy.opened("root")
        val first = policy.foregroundGeneration
        policy.stopped("root", 500)
        assertEquals(0L, policy.releaseDelay(15_500))

        policy.opened("root")
        assertNotEquals(first, policy.foregroundGeneration)
        assertNull(policy.releaseDelay(15_500))
        policy.stopped("root", 15_501)
        assertEquals(15_000L, policy.releaseDelay(15_501))
    }

    @Test
    fun systemResultsAndDrainCanOutlastTheGracePeriod() {
        val policy = UiReleasePolicy<String>()
        policy.opened("picker")
        policy.opened("command")
        policy.setBlocked("picker", true)
        policy.setBlocked("command", true)
        policy.stopped("picker", 10)
        policy.stopped("command", 20)
        assertNull(policy.releaseDelay(16_000))
        policy.setBlocked("picker", false)
        assertNull(policy.releaseDelay(16_000))
        policy.setBlocked("command", false)
        assertEquals(0L, policy.releaseDelay(16_000))
    }

    @Test
    fun failedDrainRetainsTheCurrentBackgroundSession() {
        val policy = UiReleasePolicy<String>()
        policy.opened("root")
        policy.stopped("root", 120)
        policy.setDrainUnconfirmed("root", true)
        policy.setDrainUnconfirmed("other", false)
        assertNull(policy.releaseDelay(15_120))
        policy.setDrainUnconfirmed("root", false)
        assertEquals(0L, policy.releaseDelay(15_120))
        policy.setDrainUnconfirmed("root", true)

        policy.opened("root")
        assertNull(policy.releaseDelay(15_190))
        policy.stopped("root", 16_000)
        assertEquals(0L, policy.releaseDelay(31_000))
    }

    @Test
    fun configurationRecreationCancelsTheOldStop() {
        val policy = UiReleasePolicy<String>()
        policy.opened("old")
        policy.stopped("old", 10)
        policy.destroyed("old", 12, recreating = true)
        assertNull(policy.releaseDelay(50_000))
        policy.opened("replacement")
        assertNull(policy.releaseDelay(80_000))
    }

    @Test
    fun lateDestroyOfAnotherRootDoesNotCancelTheCurrentStop() {
        val policy = UiReleasePolicy<String>()
        policy.opened("old")
        policy.opened("replacement")
        policy.stopped("old", 10)
        policy.stopped("replacement", 12)
        policy.destroyed("old", 14, recreating = true)
        assertEquals(0L, policy.releaseDelay(15_012))
    }

    @Test
    fun explicitExitReleasesAfterDestroyUnlessAnotherRootHasOpened() {
        val policy = UiReleasePolicy<String>()
        policy.opened("old")
        policy.requestExit("old")
        policy.stopped("old", 20)
        assertEquals(15_000L, policy.releaseDelay(20))
        policy.destroyed("old", 21, recreating = false)
        assertEquals(0L, policy.releaseDelay(21))
        assertTrue(policy.resumeGraceAfterExplicitExit())
        assertEquals(14_999L, policy.releaseDelay(21))

        policy.opened("old")
        policy.requestExit("old")
        policy.opened("new")
        policy.stopped("old", 22)
        policy.destroyed("old", 23, recreating = false)
        assertNull(policy.releaseDelay(23))
        policy.stopped("new", 24)
        assertEquals(15_000L, policy.releaseDelay(24))
    }
}
