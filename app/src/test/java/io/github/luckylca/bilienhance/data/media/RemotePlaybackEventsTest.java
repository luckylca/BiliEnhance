package io.github.luckylca.bilienhance.data.media;

import org.junit.Test;
import static org.junit.Assert.*;
import static io.github.luckylca.bilienhance.data.media.RemotePlaybackEvents.*;

public class RemotePlaybackEventsTest {
    @Test public void officialCoreLeavesPreparingWhenRemoteIsReady() {
        assertEquals(2, RemotePlaybackEvents.officialState(true, false, 2, true));
        assertEquals(4, RemotePlaybackEvents.officialState(true, true, 3, true));
    }
    @Test public void bufferingRetainsOfficialPlayAndPauseIntent() {
        assertEquals(4, RemotePlaybackEvents.officialState(true, true, 2, true));
        assertEquals(5, RemotePlaybackEvents.officialState(true, true, 2, false));
        assertEquals(5, RemotePlaybackEvents.officialState(true, true, 3, false));
    }
    @Test public void endAndStopHaveDistinctOfficialStates() {
        assertEquals(6, RemotePlaybackEvents.officialState(true, true, 4, true));
        assertEquals(0, RemotePlaybackEvents.officialState(false, true, 3, false));
    }
    @Test public void snapshotRecoversMissingReadyAndFrameNotifications() {
        RemotePlaybackEvents events = new RemotePlaybackEvents();
        assertEquals(PREPARED | FRAME | BUFFER_END, events.observe(true, 1, 3, 0));
        assertEquals(0, events.observe(true, 1, 3, 0));
    }
    @Test public void frameBeforeReadyWaitsForPreparation() {
        RemotePlaybackEvents events = new RemotePlaybackEvents();
        assertEquals(BUFFER_START, events.observe(false, 1, 2, 0));
        assertEquals(PREPARED | FRAME | BUFFER_END, events.observe(true, 1, 3, 0));
    }
    @Test public void bufferingEndsEvenWhenNoNewFrameIsRendered() {
        RemotePlaybackEvents events = new RemotePlaybackEvents();
        events.observe(true, 1, 3, 0);
        assertEquals(BUFFER_START, events.observe(true, 1, 2, 0));
        assertEquals(BUFFER_END, events.observe(true, 1, 3, 0));
    }
    @Test public void newOutputSurfaceHasAnotherFrameWithoutPreparingAgain() {
        RemotePlaybackEvents events = new RemotePlaybackEvents();
        events.observe(true, 1, 3, 0);
        assertEquals(FRAME, events.observe(true, 2, 3, 0));
    }
    @Test public void preSeekSnapshotsCannotOverwriteRequestedPosition() {
        RemotePlaybackEvents events = new RemotePlaybackEvents();
        assertEquals(1, events.requestSeek());
        assertFalse(events.accepts(0));
        assertTrue(events.accepts(1));
    }
    @Test public void oldCompletionCannotCompleteASecondSeek() {
        RemotePlaybackEvents events = new RemotePlaybackEvents();
        events.observe(true, 1, 3, 0);
        events.requestSeek(); events.requestSeek();
        assertEquals(0, events.observe(true, 1, 3, 1));
        assertEquals(SEEK, events.observe(true, 1, 3, 2));
        assertEquals(0, events.observe(true, 1, 3, 2));
    }
}
