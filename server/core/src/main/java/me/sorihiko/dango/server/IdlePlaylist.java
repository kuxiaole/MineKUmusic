package me.sorihiko.dango.server;

import me.sorihiko.dango.protocol.MusicProtocol.SongRef;
import java.util.concurrent.TimeUnit;

/** Queue-owner state. Keep at most one provider job alive, even across reloads and rapid joins. */
final class IdlePlaylist {
    record Attempt(SongRef song, long generation) {}
    private Attempt pending;
    private long generation, due;
    private int index, failures;
    private boolean waiting;

    void reset(boolean restart) {
        generation++;
        waiting = false;
        failures = 0;
        if (restart) index = 0;
    }
    Attempt poll(ServerConfig config, long now) {
        if (config.idlePlaylist().isEmpty()) return null;
        if (!waiting) {
            waiting = true;
            due = now + TimeUnit.SECONDS.toNanos(config.idleDelaySeconds());
        }
        if (pending != null || now - due < 0) return null;
        pending = new Attempt(config.idlePlaylist().get(index), generation);
        return pending;
    }
    boolean complete(Attempt attempt, ServerConfig config, long now, boolean success) {
        if (attempt != pending) return false;
        pending = null;
        if (attempt.generation != generation) return false;
        index = (index + 1) % config.idlePlaylist().size();
        if (success) {
            failures = 0;
            due = now;
        } else {
            failures++;
            due = now + TimeUnit.SECONDS.toNanos(failures >= config.idlePlaylist().size() ? 60 : 5);
        }
        return success;
    }
    int failures() { return failures; }
}
