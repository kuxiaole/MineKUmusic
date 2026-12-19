package me.sorihiko.dango.server;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Bounds protocol work before frame assembly, JSON parsing, and queue-executor submission. */
final class MusicIngressGate implements AutoCloseable {
    private static final int MAX_PLAYERS = 4096;
    private static final int MAX_FRAMES_PER_SECOND = 64;
    private static final int MAX_BYTES_PER_SECOND = 2 * 1024 * 1024;
    private static final int MAX_QUEUED_MESSAGES = 512;
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(1);

    private static final class Window {
        long started = System.nanoTime();
        long invalidNoticeAt;
        boolean invalidNotified;
        int frames;
        int bytes;

        synchronized boolean accept(int length, long now) {
            if (now - started >= WINDOW_NANOS) {
                started = now;
                frames = 0;
                bytes = 0;
            }
            if (length < 0 || frames >= MAX_FRAMES_PER_SECOND || bytes > MAX_BYTES_PER_SECOND - length)
                return false;
            frames++;
            bytes += length;
            return true;
        }

        synchronized boolean notifyInvalid(long now) {
            if (invalidNotified && now - invalidNoticeAt < WINDOW_NANOS) return false;
            invalidNoticeAt = now;
            invalidNotified = true;
            return true;
        }
    }

    private final ConcurrentHashMap<UUID, Window> players = new ConcurrentHashMap<>();
    private final Semaphore queued = new Semaphore(MAX_QUEUED_MESSAGES);

    boolean acceptFrame(UUID player, int length) {
        Window window = players.get(player);
        if (window == null) {
            synchronized (players) {
                window = players.get(player);
                if (window == null) {
                    if (players.size() >= MAX_PLAYERS) return false;
                    window = new Window();
                    players.put(player, window);
                }
            }
        }
        return window.accept(length, System.nanoTime());
    }

    boolean shouldNotifyInvalid(UUID player) {
        Window window = players.get(player);
        return window != null && window.notifyInvalid(System.nanoTime());
    }

    boolean reserveMessage() { return queued.tryAcquire(); }
    void releaseMessage() { queued.release(); }
    void remove(UUID player) { players.remove(player); }
    @Override public void close() { players.clear(); }
}
