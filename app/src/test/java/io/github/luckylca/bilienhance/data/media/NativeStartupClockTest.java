package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;
import static org.junit.Assert.*;

public final class NativeStartupClockTest {
    @Test public void bufferingMedia3DoesNotStartAnIjkHeuristicSourceReplacement() {
        NativeStartupClock clock = new NativeStartupClock();
        for (long time = 0; time <= 24000; time += 1000) clock.observe(2, 0, time);
        NativeStartupClock.Snapshot sample = clock.snapshot(24000, false);
        assertTrue(sample.mayRecover());
        assertTrue(sample.allowsRecoveryForEngine(false));
        assertFalse(sample.allowsRecoveryForEngine(true));
    }

    @Test public void actualMedia3ErrorStillAllowsTheGuardedRecoveryPath() {
        NativeStartupClock clock = new NativeStartupClock();
        for (long time = 0; time <= 6000; time += 1000) clock.observe(4, 100, time);
        NativeStartupClock.Snapshot sample = clock.snapshot(6000, true);
        assertTrue(sample.allowsRecoveryForEngine(true));
        assertTrue(sample.mayRecoverAfterError());
    }
    @Test public void movingRemoteEngineIsNotStartupEvenIfHostOnlySamplesBuffering() {
        NativeStartupClock clock = new NativeStartupClock();
        clock.observe(2, 1000, 0);
        NativeStartupClock.Snapshot pending = clock.snapshot(1);
        clock.noteRemotePlaybackStarted();
        clock.observe(2, 2000, 1000);
        assertFalse(pending.canReplace(2, 1000, 1001));
        assertFalse(clock.snapshot(1001).mayRecover());
        assertFalse(clock.snapshot(1001).mayRecoverAfterStall());
    }
    @Test public void remoteBufferingOnlyRecoversAfterAnActualThirtySecondStall() {
        NativeStartupClock clock = new NativeStartupClock();
        clock.noteRemotePlaybackStarted();
        for (int i = 0; i <= 30; i++) clock.observe(2, 2000, i * 1000);
        assertTrue(clock.snapshot(30001).mayRecoverAfterStall());
        assertTrue(clock.snapshot(30001).canReplace(2, 2000, 30002));
    }
    @Test public void remoteStartEvidenceNeverAuthorizesUnpausingTheHost() {
        NativeStartupClock clock = new NativeStartupClock();
        clock.noteRemotePlaybackStarted();
        for (int i = 0; i <= 40; i++) clock.observe(5, 2000, i * 1000);
        assertFalse(clock.snapshot(40001).mayRecover());
        assertFalse(clock.snapshot(40001).mayRecoverAfterStall());
    }
    @Test public void fixedResumeOffsetDoesNotConfirmPlayback() {
        NativeStartupClock clock = new NativeStartupClock();
        for (int i = 0; i < 30; i++) clock.observe(4, 830591L, i * 1000L);
        assertTrue(clock.snapshot(29001).mayRecover());
        assertFalse(clock.snapshot(29001).confirmed);
    }
    @Test public void coreProgressSuppressesRecoveryEvenWhenItemClockIsZero() {
        NativeStartupClock clock = new NativeStartupClock();
        for (int i = 0; i < 6; i++) clock.observe(4, 830591L + i * 1000L, i * 1000L);
        assertTrue(clock.snapshot(5001).confirmed);
        assertFalse(clock.snapshot(5001).mayRecover());
    }
    @Test public void unknownOrStaleCoreCannotAuthorizeSpeculativeRecovery() {
        NativeStartupClock clock = new NativeStartupClock();
        assertFalse(clock.snapshot(1000).mayRecover());
        clock.observe(4, 0, 1000);
        assertFalse(clock.snapshot(3501).mayRecover());
        assertFalse(clock.snapshot(999).mayRecover());
    }
    @Test public void bufferingOrPausedOffsetsDoNotConfirmProgress() {
        NativeStartupClock clock = new NativeStartupClock();
        clock.observe(2, 1000, 1000);
        clock.observe(2, 2000, 2000);
        assertFalse(clock.snapshot(2001).started);
    }
    @Test public void laterPauseSeekOrStallDoesNotTurnPlaybackIntoStartupAgain() {
        NativeStartupClock clock = new NativeStartupClock();
        clock.observe(4, 1000, 1000);
        clock.observe(4, 2000, 2000);
        clock.observe(2, 0, 3000);
        assertFalse(clock.snapshot(3001).mayRecover());
    }
    @Test public void frozenPositiveResumeCanBeReplacedAtTheSameOffset() {
        NativeStartupClock clock = new NativeStartupClock();
        for (int i = 0; i <= 25; i++) clock.observe(4, 1_432_775, i * 1000L);
        assertTrue(clock.snapshot(25001).canReplace(4, 1_432_775, 25002));
    }
    @Test public void sourceThatRecoversWhileResolvingReplacementIsKept() {
        NativeStartupClock clock = new NativeStartupClock();
        for (int i = 15; i <= 25; i++) clock.observe(4, 1_432_775, i * 1000L);
        assertTrue(clock.snapshot(25001).canReplace(4, 1_432_775, 25002));
        assertFalse(clock.snapshot(25001).canReplace(4, 1_433_775, 25002));
        assertFalse(clock.snapshot(25001).canReplace(4, 0, 25002)); // seek/rewind also wins
    }
    @Test public void userStateChangeWhileResolvingCannotAutoResume() {
        NativeStartupClock clock = new NativeStartupClock();
        clock.observe(2, 900_000, 25000);
        assertFalse(clock.snapshot(25001).canReplace(5, 900_000, 25002));
        clock.observe(5, 900_000, 26000);
        assertFalse(clock.snapshot(26001).mayRecover());
    }

    @Test public void aRealStartDoesNotDisableRecoveryOfALaterThirtySecondStall() {
        NativeStartupClock clock = startedClock();
        for (int i = 2; i <= 30; i++) clock.observe(4, 2000, i * 1000L);
        assertFalse(clock.snapshot(30999).mayRecoverAfterStall());
        clock.observe(4, 2000, 31000);
        NativeStartupClock.Snapshot stalled = clock.snapshot(31001);
        assertFalse(stalled.mayRecover());
        assertTrue(stalled.mayRecoverAfterStall());
        assertTrue(stalled.canReplace(4, 2000, 31002));
    }

    @Test public void pauseAndResumeRestartTheStallWindow() {
        NativeStartupClock clock = startedClock();
        for (int i = 2; i <= 40; i++) clock.observe(5, 2000, i * 1000L);
        assertFalse(clock.snapshot(40001).mayRecoverAfterStall());
        clock.observe(4, 2000, 41000);
        assertFalse(clock.snapshot(41001).mayRecoverAfterStall());
    }

    @Test public void aSamplingGapIsNotThirtySecondsOfObservedStalling() {
        NativeStartupClock clock = startedClock();
        clock.observe(4, 2000, 60000);
        assertEquals(0L, clock.snapshot(60000).stationaryMs);
        assertFalse(clock.snapshot(60001).mayRecoverAfterStall());
    }

    @Test public void progressThenASeekBackToTheOldOffsetStillInvalidatesPendingReplacement() {
        NativeStartupClock clock = eligibleStartupClock();
        NativeStartupClock.Snapshot pending = clock.snapshot(10001);
        assertTrue(pending.mayRecover());
        clock.observe(4, 3000, 11000);
        clock.observe(4, 2000, 12000);
        assertFalse(pending.canReplace(4, 2000, 12001));
    }

    @Test public void backgroundBreakInvalidatesPendingRecoveryEvenAtTheSameOffset() {
        NativeStartupClock clock = eligibleStartupClock();
        NativeStartupClock.Snapshot pending = clock.snapshot(10001);
        assertTrue(pending.mayRecover());
        clock.breakContinuity();
        clock.observe(4, 2000, 11000);
        assertFalse(pending.canReplace(4, 2000, 11001));
    }

    @Test public void anOldSnapshotCannotAuthorizeReplacementAfterSamplingStopped() {
        NativeStartupClock clock = eligibleStartupClock();
        assertFalse(clock.snapshot(10001).canReplace(4, 2000, 14000));
    }

    @Test public void fatalItemErrorCanRecoverAfterProgressButNeverUnpauseTheUser() {
        NativeStartupClock clock = startedClock();
        for (int i = 2; i <= 6; i++) clock.observe(4, 2000, i * 1000L);
        assertTrue(clock.snapshot(6001, true).mayRecoverAfterError());
        assertTrue(clock.snapshot(6001, true).canReplace(4, 2000, 6002));
        clock.observe(5, 2000, 7000);
        assertFalse(clock.snapshot(7001, true).mayRecoverAfterError());
        assertFalse(clock.snapshot(7001, true).canReplace(5, 2000, 7002));
    }

    @Test public void staleItemErrorDuringRealCoreProgressCannotStartRecovery() {
        NativeStartupClock clock = startedClock();
        for (int i = 2; i <= 40; i++) {
            clock.observe(4, i * 1000L, i * 1000L);
            assertFalse(clock.snapshot(i * 1000L + 1, true).mayRecoverAfterError());
        }
    }

    @Test public void theFirstPlayingSampleGetsTimeToStartBeforeItCanBeReplaced() {
        NativeStartupClock clock = new NativeStartupClock();
        clock.observe(2, 0, 0);
        clock.observe(4, 123_000, 1000);
        assertFalse(clock.snapshot(1001).mayRecover());
        for (int i = 2; i <= 9; i++) clock.observe(4, 123_000, i * 1000L);
        assertTrue(clock.snapshot(9001).mayRecover());
    }

    private static NativeStartupClock eligibleStartupClock() {
        NativeStartupClock clock = new NativeStartupClock();
        for (int i = 0; i <= 10; i++) clock.observe(4, 2000, i * 1000L);
        return clock;
    }

    private static NativeStartupClock startedClock() {
        NativeStartupClock clock = new NativeStartupClock();
        clock.observe(4, 1000, 0);
        clock.observe(4, 2000, 1000);
        return clock;
    }
}
