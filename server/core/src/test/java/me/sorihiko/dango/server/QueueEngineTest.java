package me.sorihiko.dango.server;

import me.sorihiko.dango.protocol.MusicProtocol.Track;
import static me.sorihiko.dango.protocol.MusicProtocol.formatWait;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class QueueEngineTest {
    private final AtomicLong clock = new AtomicLong();
    private QueueEngine engine(int limit, int cooldown) { return new QueueEngine(clock::get, limit, 100, cooldown); }
    private Track song(long id) { return new Track(id, "Synthetic track " + id, List.of("Test artist"), 180000, ""); }
    @Test void rejectsOversizedTrackMetadataBeforeItEntersTheQueue() {
        QueueEngine e = engine(3, 0); e.subscribe("a");
        Track oversized = song(1);
        oversized.name = "x".repeat(257);
        assertThrows(IllegalArgumentException.class, () -> e.add("a", "A", oversized));
    }
    @Test void historyOnlyContainsTracksThatStartedAndSurvivesRestartsOnce() {
        QueueEngine e = engine(3, 0); e.subscribe("a");
        e.add("a", "A", song(1)); e.selectNext(); e.skip();
        e.pause(true); e.add("a", "A", song(2)); e.selectNext(); e.ready(); e.clear();
        assertTrue(e.history().isEmpty());
        e.add("a", "A", song(3)); e.selectNext(); e.ready(); e.pause(false);
        e.add("a", "A", song(4));
        var saved = e.save();
        e.restore(saved); e.ready(); e.clear(); e.skip();
        assertEquals(1, e.history().size());
        assertEquals(3, e.history().getFirst().track.id);
        assertEquals(saved.get("startedAt").getAsLong(), e.history().getFirst().playedAt);
        assertFalse(e.state().has("history"));
        var legacy = e.save();
        legacy.remove("history"); legacy.remove("historySize"); legacy.remove("startedAt");
        e.restore(legacy); assertTrue(e.history().isEmpty());
    }
    @Test void minusOneLimitsAllowUnlimitedPendingSongsAndBatches() {
        QueueEngine e = new QueueEngine(clock::get, -1, -1, 0); e.subscribe("a");
        for (int i = 1; i <= 1005; i++) assertNotNull(e.add("a", "A", song(i)));
        assertEquals(1005, e.queue().size());
        assertEquals(Integer.MAX_VALUE - 1005, e.queueRoom());
        e.validateBatchRequest("a");
        var added = e.addBatch("a", "A", List.of(song(2000), song(2001)), Integer.MAX_VALUE - 1005);
        assertEquals(2, added.size());
        assertEquals(1007, e.queue().size());
        e.restore(e.save());
        assertEquals(1007, e.queue().size());
    }
    @Test void clearHistoryKeepsCurrentAndPendingSongs() {
        QueueEngine e = engine(3, 0); e.subscribe("a");
        e.add("a", "A", song(1)); e.selectNext(); e.ready();
        e.add("a", "A", song(2));
        e.skip();
        assertEquals(1, e.history().size());
        long revision = e.revision(), historyRevision = e.historyRevision();
        assertEquals(1, e.clearHistory());
        assertTrue(e.history().isEmpty());
        assertTrue(e.revision() > revision);
        assertTrue(e.historyRevision() > historyRevision);
        assertEquals(1, e.queue().size());
        assertTrue(e.save().getAsJsonArray("history").isEmpty());
        assertEquals(0, e.clearHistory());
    }
    @Test void historyIsBoundedNewestFirstAndValidatedBeforeRestore() {
        QueueEngine e = engine(3, 0); e.subscribe("a");
        for (int i = 1; i <= 53; i++) { e.add("a", "A", song(i)); e.selectNext(); e.ready(); e.skip(); }
        e.restore(e.save());
        assertEquals(50, e.history().size()); assertEquals(53, e.history().getFirst().track.id);
        assertEquals(4, e.history().getLast().track.id);
        var damaged = e.save();
        damaged.getAsJsonArray("history").get(0).getAsJsonObject().addProperty("playedAt", -1);
        assertThrows(IllegalArgumentException.class, () -> e.restore(damaged));
        assertEquals(53, e.history().getFirst().track.id);
    }
    @Test void waitIncludesPreviousPagesAndCurrentRemainderAndFreezesWhenPaused() {
        QueueEngine e = engine(30, 0); e.subscribe("a");
        e.add("a", "A", song(1)); e.selectNext(); e.ready();
        for (int i = 2; i <= 22; i++) e.add("a", "A", song(i));
        clock.set(12_000_000_000L);
        assertEquals(3_600_000, e.beforePageMs(20));
        assertEquals(3_768_000, e.waitMs(20));
        assertEquals("1:02:48", formatWait(e.waitMs(20)));
        assertEquals("2:48", formatWait(e.waitMs(0)));
        e.pause(true); clock.set(80_000_000_000L); assertEquals(3_768_000, e.waitMs(20));
        e.remove("a", e.queue().getFirst().entryId, false); assertEquals(3_588_000, e.waitMs(19));
    }
    @Test void automaticTrackYieldsOnlyToAcceptedRequestsAndNeverResumesWithoutListeners() {
        QueueEngine e = engine(1, 30); e.subscribe("a");
        e.playAutomatic(song(1), "Auto");
        e.validateRequest("a", 2); assertTrue(e.automatic());
        QueueEngine restarted = engine(1, 30); restarted.restore(e.save());
        assertNull(restarted.current()); assertTrue(restarted.history().getFirst().automatic);
        e.addAccepted("payment", "a", "A", song(2)); assertFalse(e.automatic());
        assertEquals(2, e.selectNext().track.id); assertEquals(1, e.history().size());
        assertTrue(e.history().getFirst().automatic); assertEquals("Auto", e.history().getFirst().requesterName);
        assertThrows(QueueEngine.RuleException.class, () -> e.validateRequest("a", 3));
    }
    @Test void queueRevisionTracksOnlyChangesToPendingSongs() {
        QueueEngine e = engine(3, 0);
        e.subscribe("a"); assertEquals(0, e.queueRevision());
        e.add("a", "A", song(1));
        long queued = e.queueRevision();
        e.selectNext(); assertTrue(e.queueRevision() > queued);
        long selected = e.queueRevision();
        e.ready(); e.subscribe("b"); e.vote("a"); e.unsubscribe("a"); e.pause(true);
        assertEquals(selected, e.state().get("queueRevision").getAsLong());
        var second = e.add("b", "B", song(2)); queued = e.queueRevision();
        e.remove("b", second.entryId, false); assertTrue(e.queueRevision() > queued);
        e.add("b", "B", song(3)); queued = e.queueRevision();
        e.clear(); assertTrue(e.queueRevision() > queued);
        long empty = e.queueRevision(); e.clear(); assertEquals(empty, e.queueRevision());
    }
    @Test void requestsRequireSubscription() {
        QueueEngine e = engine(3, 0);
        assertThrows(QueueEngine.RuleException.class, () -> e.add("a", "A", song(1)));
        e.subscribe("a"); assertNotNull(e.add("a", "A", song(1)));
    }
    @Test void fifoAndCurrentSongDoesNotConsumePendingLimit() {
        QueueEngine e = engine(3, 0); e.subscribe("a");
        e.add("a", "A", song(1)); assertEquals(1, e.selectNext().track.id); e.ready();
        e.add("a", "A", song(2)); e.add("a", "A", song(3)); e.add("a", "A", song(4));
        assertThrows(QueueEngine.RuleException.class, () -> e.add("a", "A", song(5)));
        e.skip(); assertEquals(2, e.selectNext().track.id);
    }
    @Test void duplicateTracksAndCooldownAreChecked() {
        QueueEngine e = engine(3, 30); e.subscribe("a"); e.subscribe("b");
        e.add("a", "A", song(1)); e.selectNext(); e.ready();
        assertThrows(QueueEngine.RuleException.class, () -> e.add("a", "A", song(2)));
        assertThrows(QueueEngine.RuleException.class, () -> e.add("b", "B", song(1)));
        clock.set(30_000_000_000L); assertNotNull(e.add("a", "A", song(2)));
    }
    @Test void withdrawActuallyRemovesOnlyOwnedPendingSong() {
        QueueEngine e = engine(3, 0); e.subscribe("a"); e.subscribe("b");
        var entry = e.add("a", "A", song(1));
        assertThrows(QueueEngine.RuleException.class, () -> e.remove("b", entry.entryId, false));
        e.remove("a", entry.entryId, false); assertTrue(e.queue().isEmpty());
    }
    @Test void skipVoteRequiresFifteenPercentAndVotesDoNotDuplicate() {
        QueueEngine e = engine(3, 0); e.subscribe("a"); e.subscribe("b");
        for (int i = 0; i < 5; i++) e.subscribe("listener" + i);
        e.add("a", "A", song(1)); e.selectNext(); e.ready();
        assertFalse(e.vote("a")); assertFalse(e.vote("a")); assertEquals(1, e.votes());
        assertTrue(e.vote("b")); e.skip(); assertEquals(0, e.votes());
    }
    @Test void voteThresholdRoundsUpAndSnapshotMatchesTheDecision() {
        int[] counts = {1, 6, 7, 13, 14, 20, 21, 100};
        int[] required = {1, 1, 2, 2, 3, 3, 4, 15};
        for (int c = 0; c < counts.length; c++) {
            QueueEngine e = engine(3, 0);
            assertEquals(1, e.votesRequired());
            for (int i = 0; i < counts[c]; i++) e.subscribe("listener" + i);
            e.add("listener0", "Fixture listener", song(1)); e.selectNext(); e.ready();
            assertEquals(required[c], e.state().get("votesRequired").getAsInt(), "Listeners: " + counts[c]);
            for (int i = 0; i < required[c]; i++) assertEquals(i == required[c] - 1, e.vote("listener" + i));
        }
    }
    @Test void voterNamesKeepTheirOrderAndOriginalInitiatorUntilAllVotesAreGone() {
        QueueEngine e = engine(3, 0);
        for (int i = 0; i < 21; i++) e.subscribe("listener" + i);
        e.add("listener0", "Alice", song(1)); e.selectNext(); e.ready();
        assertFalse(e.vote("listener0", "Alice"));
        assertFalse(e.vote("listener1", "Bob"));
        assertFalse(e.vote("listener0", "Duplicate name"));
        assertEquals("Alice", e.voteInitiator()); assertEquals(List.of("Alice", "Bob"), e.voterNames());
        List<String> snapshot = e.voterNames();
        assertFalse(e.unsubscribe("listener0"));
        assertEquals("Alice", e.voteInitiator()); assertEquals(List.of("Bob"), e.voterNames());
        assertEquals(List.of("Alice", "Bob"), snapshot);
        assertFalse(e.unsubscribe("listener1"));
        assertEquals("", e.voteInitiator()); assertTrue(e.voterNames().isEmpty());
        assertFalse(e.vote("listener2", "Carol")); assertEquals("Carol", e.voteInitiator());
        var saved = e.save();
        e.restore(saved); assertEquals("", e.voteInitiator()); assertTrue(e.voterNames().isEmpty());
        e.subscribe("listener2"); e.vote("listener2", "Carol");
        e.skip(); assertEquals("", e.voteInitiator()); assertTrue(e.voterNames().isEmpty());
    }
    @Test void nonVoterLeavingCanReachTheLowerThreshold() {
        QueueEngine e = engine(3, 0);
        for (int i = 0; i < 7; i++) e.subscribe("listener" + i);
        e.add("listener0", "Fixture listener", song(1)); e.selectNext(); e.ready();
        assertFalse(e.vote("listener0"));
        assertTrue(e.unsubscribe("listener6"));
        assertEquals(1, e.votesRequired()); assertEquals(1, e.votes());
    }
    @Test void newSubscriberRaisesThresholdAndLeavingVoterLosesTheirVote() {
        QueueEngine e = engine(3, 0);
        for (int i = 0; i < 13; i++) e.subscribe("listener" + i);
        e.add("listener0", "Fixture listener", song(1)); e.selectNext(); e.ready();
        assertFalse(e.vote("listener0"));
        e.subscribe("listener13"); assertEquals(3, e.votesRequired());
        assertFalse(e.vote("listener1"));
        assertFalse(e.unsubscribe("listener0")); assertEquals(1, e.votes());
        e.subscribe("listener0"); assertEquals(3, e.votesRequired());
        assertFalse(e.vote("listener0")); assertTrue(e.vote("listener2"));
    }
    @Test void leavingRemovesVoteAndRetainsQueuedRequests() {
        QueueEngine e = engine(3, 0); e.subscribe("a"); e.subscribe("b");
        for (int i = 0; i < 5; i++) e.subscribe("listener" + i);
        e.add("a", "A", song(1)); e.selectNext(); e.ready(); e.add("a", "A", song(2)); e.vote("a");
        e.unsubscribe("a"); assertEquals(0, e.votes()); assertEquals(1, e.queue().size());
    }
    @Test void withdrawalRequiresSubscriptionButAdminRemovalDoesNot() {
        QueueEngine e = engine(3, 0); e.subscribe("a");
        var entry = e.add("a", "A", song(1)); e.unsubscribe("a");
        assertThrows(QueueEngine.RuleException.class, () -> e.remove("a", entry.entryId, false));
        e.remove("console", entry.entryId, true); assertTrue(e.queue().isEmpty());
    }
    @Test void noListenersDoesNotPauseClockAndEmptyQueueStaysEmpty() {
        QueueEngine e = engine(3, 0); e.subscribe("a"); e.add("a", "A", song(1)); e.selectNext(); e.ready();
        e.unsubscribe("a"); clock.set(180_000_000_000L); assertTrue(e.ended());
        e.skip(); assertNull(e.selectNext());
    }
    @Test void pauseFreezesClockAndResumeContinues() {
        QueueEngine e = engine(3, 0); e.subscribe("a"); e.add("a", "A", song(1)); e.selectNext(); e.ready();
        clock.set(5_000_000_000L); e.pause(true); clock.set(80_000_000_000L); assertEquals(5000, e.position());
        e.pause(false); clock.set(81_000_000_000L); assertEquals(6000, e.position());
    }
    @Test void restoredProgressExcludesDowntimeAndUsesNewPlaybackInstance() {
        QueueEngine e = engine(3, 0); e.subscribe("a"); e.add("a", "A", song(1)); e.selectNext(); e.ready();
        clock.set(15_000_000_000L); var saved = e.save(); String oldInstance = e.instance();
        clock.set(300_000_000_000L); QueueEngine restored = engine(3, 0); restored.restore(saved);
        assertEquals(15000, restored.position()); assertFalse(restored.isReady()); assertNotEquals(oldInstance, restored.instance());
        restored.ready(); clock.set(301_000_000_000L); assertEquals(16000, restored.position()); assertEquals(0, restored.listeners());
    }
}
