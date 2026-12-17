package dev.androidfly.driver

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveInterruptionTest {
    @Test fun waitsForTheSameWindowsTreeUntilTwentySeconds() {
        val interruption = LiveInterruption()
        assertTrue(interruption.missingTree(12, 1_000))
        assertTrue(interruption.missingTree(12, 1_000))
        assertTrue(interruption.missingTree(12, 20_999))
        assertFalse(interruption.missingTree(12, 21_000))
        assertFalse(interruption.missingTree(12, 21_001))
    }

    @Test fun changingWindowStartsANewPeriodEvenAfterExpiry() {
        val interruption = LiveInterruption()
        assertTrue(interruption.missingTree(12, 1_000))
        assertFalse(interruption.missingTree(12, 21_000))
        assertTrue(interruption.missingTree(13, 21_001))
        assertTrue(interruption.missingTree(13, 41_000))
        assertFalse(interruption.missingTree(13, 41_001))
        assertTrue(interruption.missingTree(12, 41_002))
    }

    @Test fun resetRestartsThePeriodBeforeOrAfterExpiry() {
        val interruption = LiveInterruption()
        assertTrue(interruption.missingTree(12, 0))
        interruption.reset()
        assertTrue(interruption.missingTree(12, 19_000))
        assertTrue(interruption.missingTree(12, 38_999))
        assertFalse(interruption.missingTree(12, 39_000))
        interruption.reset()
        assertTrue(interruption.missingTree(12, 50_000))
        assertFalse(interruption.missingTree(12, 70_000))
    }

    @Test fun gapsDoNotRestartTheSameWindowsPeriod() {
        val interruption = LiveInterruption()
        assertTrue(interruption.missingTree(12, 10_000))
        assertFalse(interruption.missingTree(12, 30_001))
        assertFalse(interruption.missingTree(12, 30_002))
    }

    @Test fun backwardOrOverflowingClockFailsClosedUntilResetOrWindowChange() {
        val interruption = LiveInterruption()
        assertTrue(interruption.missingTree(12, 1_000))
        assertFalse(interruption.missingTree(12, 999))
        assertFalse(interruption.missingTree(12, 1_001))
        assertTrue(interruption.missingTree(13, Long.MIN_VALUE))
        assertFalse(interruption.missingTree(13, Long.MAX_VALUE))
        assertFalse(interruption.missingTree(13, Long.MIN_VALUE + 1))
        interruption.reset()
        assertTrue(interruption.missingTree(12, Long.MAX_VALUE - 19_999))
        assertTrue(interruption.missingTree(12, Long.MAX_VALUE))
    }

    @Test fun briefDisruptionNeverMutes() {
        val mute = LiveWindowMute()
        for (time in listOf(0L, 550L, 1_100L, 1_650L, 2_200L, 2_300L)) {
            assertFalse(mute.shouldMute(immediate = false, nowMs = time))
        }
        mute.reset()
        assertFalse(mute.shouldMute(immediate = false, nowMs = 2_850L))
    }

    @Test fun verificationSeparatesShortDisruptions() {
        val mute = LiveWindowMute()
        assertFalse(mute.shouldMute(false, 1_000))
        assertFalse(mute.shouldMute(false, 3_300))
        mute.reset()
        assertFalse(mute.shouldMute(false, 3_850))
        assertFalse(mute.shouldMute(false, 7_849))
        mute.reset()
        assertFalse(mute.shouldMute(false, 7_850))
    }

    @Test fun immediateSignalsMuteWithoutWaitingAndRemainSticky() {
        val mute = LiveWindowMute()
        assertTrue(mute.shouldMute(true, 1_000))
        assertTrue(mute.shouldMute(false, 1_001))
        mute.reset()
        assertFalse(mute.shouldMute(false, 2_000))
        assertTrue(mute.shouldMute(true, 2_001))
        assertTrue(mute.shouldMute(false, 2_002))
    }

    @Test fun sustainedAmbiguityMutesAtFourSecondsUntilReset() {
        val mute = LiveWindowMute()
        assertFalse(mute.shouldMute(false, 1_000))
        assertFalse(mute.shouldMute(false, 4_999))
        assertTrue(mute.shouldMute(false, 5_000))
        assertTrue(mute.shouldMute(false, 5_550))
        mute.reset()
        assertFalse(mute.shouldMute(false, 6_100))
        assertFalse(mute.shouldMute(false, 10_099))
        assertTrue(mute.shouldMute(false, 10_100))
    }

    @Test fun muteStateIsIndependentOfTheMissingTreeTimeout() {
        val interruption = LiveInterruption()
        val mute = LiveWindowMute()
        assertTrue(interruption.missingTree(12, 0))
        assertFalse(mute.shouldMute(false, 0))
        assertTrue(mute.shouldMute(false, 4_000))
        mute.reset()
        assertTrue(interruption.missingTree(12, 19_999))
        assertFalse(interruption.missingTree(12, 20_000))
        assertTrue(mute.shouldMute(true, 20_001))
        interruption.reset()
        assertTrue(mute.shouldMute(false, 20_002))
    }

    @Test fun nonMonotonicOrOverflowingTimeMutesUntilReset() {
        val mute = LiveWindowMute()
        assertFalse(mute.shouldMute(false, 1_000))
        assertTrue(mute.shouldMute(false, 999))
        assertTrue(mute.shouldMute(false, 1_001))
        mute.reset()
        assertFalse(mute.shouldMute(false, Long.MIN_VALUE))
        assertTrue(mute.shouldMute(false, Long.MAX_VALUE))
    }
}
