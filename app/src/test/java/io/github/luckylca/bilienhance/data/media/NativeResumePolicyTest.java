package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;
import static org.junit.Assert.*;

public final class NativeResumePolicyTest {
    @Test public void failedOpeningCannotEraseThePendingResume() {
        assertEquals(826_859L, NativeResumePolicy.switchPosition(0,826_859,false,1_560_000));
    }
    @Test public void anAlreadyPlayingItemUsesItsCurrentPosition() {
        assertEquals(900_000L, NativeResumePolicy.switchPosition(900_000,826_859,true,1_560_000));
    }
    @Test public void intentionalRewindToZeroRemainsZeroAfterPlaybackWasObserved() {
        assertEquals(0L, NativeResumePolicy.switchPosition(0,826_859,true,1_560_000));
    }
    @Test public void completedEpisodeRestartsRatherThanSeekingPastTheEnd() {
        assertEquals(0L, NativeResumePolicy.switchPosition(1_560_000,826_859,true,1_560_000));
    }
    @Test public void unknownDurationAndAbsentHistoryDoNotInventAResume() {
        assertEquals(0L, NativeResumePolicy.switchPosition(-1,0,false,0));
        assertEquals(826_859L, NativeResumePolicy.switchPosition(0,826_859,false,0));
    }
    @Test public void failedManualOpeningUsesTheLatestSameEpisodeHistory() {
        assertEquals(1_004_000L, NativeResumePolicy.switchPosition(0,826_859,true,
                1_560_000,true,1_004_000));
    }
    @Test public void aPlayingRewindIsNotOverriddenByHistory() {
        assertEquals(0L, NativeResumePolicy.switchPosition(0,826_859,true,
                1_560_000,false,1_004_000));
    }
    @Test public void completedSavedEpisodeStillRestarts() {
        assertEquals(0L, NativeResumePolicy.switchPosition(0,826_859,true,
                1_560_000,true,1_559_500));
    }
}
