package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.protocol.MusicProtocol.Entry;
import me.sorihiko.dango.protocol.MusicProtocol.HistoryItem;
import me.sorihiko.dango.protocol.MusicProtocol.Track;
import java.util.*;
import java.util.function.LongSupplier;

/** All calls belong to the coordinator executor; no platform objects enter this class. */
public final class QueueEngine {
    static final int HISTORY_LIMIT = 50;
    private static final int MAX_TRACK_NAME = 256;
    private static final int MAX_ARTISTS = 32;
    private static final int MAX_ARTIST_NAME = 128;
    private static final int MAX_COVER_URL = 2048;
    private static final long MAX_TRACK_DURATION_MS = 24L * 60 * 60 * 1000;
    private static final String AUTOMATIC = "autoplay";
    public static final class RuleException extends IllegalArgumentException {
        public RuleException(String message) { super(message); }
    }
    private final LongSupplier clock;
    private int playerLimit, queueLimit;
    private long cooldownNanos;
    private final List<Entry> queue = new ArrayList<>();
    private final List<HistoryItem> history = new ArrayList<>();
    private final Set<String> listeners = new HashSet<>();
    private final Map<String, String> votes = new LinkedHashMap<>();
    private final Map<String, Long> lastRequest = new HashMap<>();
    private Entry current;
    private String instance = "";
    private String voteInitiator = "";
    private boolean paused, ready;
    private long baseMs, anchorNanos, revision, queueRevision, historyRevision, startedAt;

    public QueueEngine(LongSupplier clock, int playerLimit, int queueLimit, long cooldownSeconds) {
        this.clock = clock;
        configure(playerLimit, queueLimit, cooldownSeconds);
    }
    public void configure(int playerLimit, int queueLimit, long cooldownSeconds) {
        this.playerLimit = playerLimit; this.queueLimit = queueLimit;
        cooldownNanos = cooldownSeconds * 1_000_000_000L;
    }
    public boolean subscribed(String id) { return listeners.contains(id); }
    public void subscribe(String id) { if (listeners.add(id)) revision++; }
    public boolean unsubscribe(String id) {
        if (listeners.remove(id)) revision++;
        votes.remove(id);
        if (votes.isEmpty()) voteInitiator = "";
        return voteThresholdReached();
    }
    public void validateRequest(String id, long songId) {
        validateRequest(id, new MusicProtocol.SongRef("netease", Long.toString(songId)));
    }
    public void validateRequest(String id, MusicProtocol.SongRef song) {
        if (!subscribed(id)) throw new RuleException("Join the channel before requesting a song");
        if (queueLimit >= 0 && queue.size() >= queueLimit) throw new RuleException("The queue is full");
        if (playerLimit >= 0 && queue.stream().filter(e -> e.requesterId.equals(id)).count() >= playerLimit)
            throw new RuleException("Your pending-song limit has been reached");
        Long last = lastRequest.get(id);
        if (last != null && clock.getAsLong() - last < cooldownNanos) throw new RuleException("Please wait before requesting another song");
        if (current != null && current.track.ref().equals(song) || queue.stream().anyMatch(e -> e.track.ref().equals(song)))
            throw new RuleException("This song is already playing or queued");
    }
    public Entry add(String id, String name, Track track) {
        validateRequest(id, track.ref());
        return addAccepted(UUID.randomUUID().toString(), id, name, track);
    }
    /** A paid request was validated and reserved before withdrawal, so disconnecting cannot discard it. */
    Entry addAccepted(String entryId, String id, String name, Track track) {
        validateTrack(track);
        if (current != null && current.entryId.equals(entryId)) return current;
        for (Entry existing : queue) if (existing.entryId.equals(entryId)) return existing;
        if (automatic()) skip();
        Entry entry = new Entry(track, id, name); entry.entryId = entryId; queue.add(entry);
        lastRequest.put(id, clock.getAsLong()); queueRevision = ++revision; return entry;
    }
    /** Batch requests validate the queue and cooldown once; per-player pending limits use the batch-limit setting instead. */
    public void validateBatchRequest(String id) {
        if (!subscribed(id)) throw new RuleException("Join the channel before requesting a song");
        if (queueLimit >= 0 && queue.size() >= queueLimit) throw new RuleException("The queue is full");
        Long last = lastRequest.get(id);
        if (last != null && clock.getAsLong() - last < cooldownNanos) throw new RuleException("Please wait before requesting another song");
    }
    public int queueRoom() { return queueLimit < 0 ? Integer.MAX_VALUE - queue.size() : Math.max(0, queueLimit - queue.size()); }
    public List<Entry> addBatch(String id, String name, List<Track> tracks, int limit) {
        List<Entry> added = new ArrayList<>();
        if (limit <= 0 || (queueLimit >= 0 && queue.size() >= queueLimit)) return added;
        if (automatic()) skip();
        int room = queueLimit < 0 ? limit : Math.min(limit, queueLimit - queue.size());
        Set<MusicProtocol.SongRef> present = new HashSet<>();
        if (current != null) present.add(current.track.ref());
        for (Entry entry : queue) present.add(entry.track.ref());
        for (Track track : tracks) {
            if (added.size() >= room) break;
            validateTrack(track);
            if (!present.add(track.ref())) continue;
            Entry entry = new Entry(track, id, name);
            queue.add(entry);
            added.add(entry);
        }
        if (!added.isEmpty()) {
            lastRequest.put(id, clock.getAsLong());
            queueRevision = ++revision;
        }
        return added;
    }
    public void remove(String id, String entryId, boolean admin) {
        if (!admin && !subscribed(id)) throw new RuleException("Join the channel before withdrawing a song");
        Entry found = queue.stream().filter(e -> e.entryId.equals(entryId)).findFirst()
                .orElseThrow(() -> new RuleException("That pending song no longer exists"));
        if (!admin && !found.requesterId.equals(id)) throw new RuleException("You can only withdraw your own songs");
        queue.remove(found); queueRevision = ++revision;
    }
    public boolean vote(String id) {
        return vote(id, id);
    }
    public boolean vote(String id, String name) {
        if (!subscribed(id)) throw new RuleException("Join the channel before voting");
        if (current == null) throw new RuleException("Nothing is playing");
        if (!votes.containsKey(id)) {
            if (votes.isEmpty()) voteInitiator = name;
            votes.put(id, name); revision++;
        }
        return voteThresholdReached();
    }
    public int votesRequired() { return Math.max(1, (int) ((listeners.size() * 15L + 99) / 100)); }
    private boolean voteThresholdReached() { return current != null && !listeners.isEmpty() && votes.size() >= votesRequired(); }
    private void clearVotes() { votes.clear(); voteInitiator = ""; }
    public void skip() {
        if (current != null && startedAt > 0) {
            history.addFirst(new HistoryItem(current.track, current.requesterName, startedAt, automatic()));
            if (history.size() > HISTORY_LIMIT) history.removeLast();
            historyRevision = revision + 1;
        }
        current = null; instance = ""; startedAt = 0; baseMs = 0; ready = false; clearVotes(); revision++;
    }
    public void clear() {
        skip();
        if (!queue.isEmpty()) { queue.clear(); queueRevision = revision; }
    }
    public Entry selectNext() {
        if (current == null && !queue.isEmpty()) {
            current = queue.remove(0); instance = UUID.randomUUID().toString();
            baseMs = 0; ready = false; clearVotes(); queueRevision = ++revision;
        }
        return current;
    }
    boolean automatic() { return current != null && AUTOMATIC.equals(current.requesterId); }
    void playAutomatic(Track track, String name) {
        if (current != null || !queue.isEmpty() || paused || listeners.isEmpty()) throw new IllegalStateException("Channel is not idle");
        current = new Entry(track, AUTOMATIC, name);
        instance = UUID.randomUUID().toString();
        ready();
    }
    public void ready() {
        ready = true; anchorNanos = clock.getAsLong(); revision++;
        markStarted();
    }
    public void pause(boolean value) {
        baseMs = position(); anchorNanos = clock.getAsLong(); paused = value; revision++;
        markStarted();
    }
    private void markStarted() {
        if (current != null && ready && !paused && startedAt == 0) startedAt = System.currentTimeMillis();
    }
    public long position() {
        if (current == null) return 0;
        return Math.min(current.track.durationMs, baseMs + (ready && !paused ? Math.max(0, (clock.getAsLong() - anchorNanos) / 1_000_000L) : 0));
    }
    public boolean ended() { return current != null && ready && !paused && position() >= current.track.durationMs; }
    public Entry current() { return current; }
    public String instance() { return instance; }
    public boolean isReady() { return ready; }
    public boolean paused() { return paused; }
    public long revision() { return revision; }
    public long queueRevision() { return queueRevision; }
    long historyRevision() { return historyRevision; }
    List<HistoryItem> history() { return Collections.unmodifiableList(history); }
    /** Clears the channel play history without affecting the current song or pending queue. */
    public int clearHistory() {
        int count = history.size();
        if (count == 0) return 0;
        history.clear();
        historyRevision = ++revision;
        return count;
    }
    long beforePageMs(int from) {
        long duration = 0;
        for (int i = 0; i < from; i++) duration += queue.get(i).track.durationMs;
        return duration;
    }
    long waitMs(int index) {
        return beforePageMs(index) + (current == null ? 0 : current.track.durationMs - position());
    }
    public List<Entry> queue() { return Collections.unmodifiableList(queue); }
    public int listeners() { return listeners.size(); }
    public int votes() { return votes.size(); }
    public String voteInitiator() { return voteInitiator; }
    public List<String> voterNames() { return List.copyOf(votes.values()); }
    public void pruneCooldowns() { lastRequest.entrySet().removeIf(e -> clock.getAsLong() - e.getValue() >= cooldownNanos); }

    public JsonObject state() {
        JsonObject out = new JsonObject();
        out.addProperty("revision", revision); out.addProperty("instance", instance);
        out.addProperty("queueRevision", queueRevision);
        out.addProperty("historyRevision", historyRevision); out.addProperty("historySize", history.size());
        out.addProperty("automatic", automatic());
        out.add("current", MusicProtocol.GSON.toJsonTree(current));
        out.addProperty("positionMs", position()); out.addProperty("paused", paused);
        out.addProperty("ready", ready); out.addProperty("listeners", listeners.size());
        out.addProperty("votes", votes.size()); out.addProperty("votesRequired", votesRequired());
        out.addProperty("queueSize", queue.size());
        return out;
    }
    public JsonObject save() {
        JsonObject out = state();
        out.add("queue", MusicProtocol.GSON.toJsonTree(queue));
        out.add("history", MusicProtocol.GSON.toJsonTree(history));
        out.addProperty("startedAt", startedAt);
        return out;
    }
    public void restore(JsonObject saved) {
        // Validate the whole checkpoint before touching live state or trying another backup.
        JsonArray items = saved.getAsJsonArray("queue");
        if (items == null || MusicProtocol.number(saved, "queueSize", items.size()) != items.size())
            throw new IllegalArgumentException("Invalid saved queue size");
        Set<String> ids = new HashSet<>();
        List<Entry> restored = new ArrayList<>();
        for (JsonElement item : items) restored.add(readEntry(item, ids));
        Entry playing = !saved.has("current") || saved.get("current").isJsonNull() ? null : readEntry(saved.get("current"), ids);
        List<HistoryItem> past = new ArrayList<>();
        if (saved.has("history")) {
            JsonArray rows = saved.getAsJsonArray("history");
            if (rows.size() > HISTORY_LIMIT || MusicProtocol.number(saved, "historySize", rows.size()) != rows.size())
                throw new IllegalArgumentException("Invalid saved history size");
            for (JsonElement row : rows) {
                HistoryItem item = MusicProtocol.GSON.fromJson(row, HistoryItem.class);
                if (item == null || item.requesterName == null || item.playedAt <= 0)
                    throw new IllegalArgumentException("Invalid saved history item");
                validateTrack(item.track);
                past.add(item);
            }
        }
        long start = MusicProtocol.number(saved, "startedAt", 0);
        long position = MusicProtocol.number(saved, "positionMs", 0);
        boolean wasPaused = MusicProtocol.bool(saved, "paused", false);
        queue.clear(); queue.addAll(restored); current = playing; clearVotes(); listeners.clear(); lastRequest.clear();
        history.clear(); history.addAll(past); startedAt = playing == null ? 0 : Math.max(0, start);
        baseMs = current == null ? 0 : Math.max(0, Math.min(current.track.durationMs, position));
        paused = wasPaused; ready = false;
        instance = current == null ? "" : UUID.randomUUID().toString(); historyRevision = queueRevision = ++revision;
        if (automatic()) skip();
    }
    private static Entry readEntry(JsonElement item, Set<String> ids) {
        Entry entry = MusicProtocol.GSON.fromJson(item, Entry.class);
        if (entry == null || entry.entryId == null || entry.entryId.isBlank() || !ids.add(entry.entryId)
                || entry.requesterId == null || entry.requesterId.isBlank() || entry.requesterName == null)
            throw new IllegalArgumentException("Invalid saved queue entry");
        validateTrack(entry.track);
        return entry;
    }
    static void validateTrack(Track track) {
        if (track == null || track.durationMs <= 0 || track.durationMs > MAX_TRACK_DURATION_MS
                || track.name == null || track.name.isBlank() || track.name.length() > MAX_TRACK_NAME
                || track.artists == null || track.artists.size() > MAX_ARTISTS || track.coverUrl == null
                || track.coverUrl.length() > MAX_COVER_URL)
            throw new IllegalArgumentException("Invalid saved track");
        if (track.name.chars().anyMatch(Character::isISOControl) || track.coverUrl.chars().anyMatch(Character::isISOControl)
                || track.artists.stream().anyMatch(artist -> artist == null || artist.isBlank()
                || artist.length() > MAX_ARTIST_NAME || artist.chars().anyMatch(Character::isISOControl)))
            throw new IllegalArgumentException("Invalid saved track");
        track.ref();
    }
}
