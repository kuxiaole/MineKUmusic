package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.server.MusicServer.Purchase;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static me.sorihiko.dango.protocol.MusicProtocol.GSON;

/** Load once on startup. Subsequent writes are serialized by the state worker. */
final class QueueStore {
    private static final int BACKUPS = 3;
    private final Path primary, recovery;
    private final MusicServer.Endpoint endpoint;
    private boolean recovering;
    private volatile boolean backupFailed;
    private long lastBackup;

    QueueStore(Path directory, MusicServer.Endpoint endpoint) {
        primary = directory.resolve("queue.json");
        recovery = directory.resolve("queue.recovery.json");
        this.endpoint = endpoint;
    }
    private Path backup(int number) { return primary.resolveSibling("queue.json.bak." + number); }
    boolean recovering() { return recovering; }
    boolean backupFailed() { return backupFailed; }

    Purchase load(QueueEngine engine) throws IOException {
        List<Path> alternatives = new ArrayList<>();
        alternatives.add(recovery);
        for (int i = 1; i <= BACKUPS; i++) alternatives.add(backup(i));
        if (Files.notExists(primary) && alternatives.stream().allMatch(Files::notExists)) return null;
        try {
            return read(primary, engine);
        } catch (IOException | RuntimeException error) {
            recovering = true;
            String restored = "empty queue";
            for (Path candidate : alternatives) {
                if (Files.notExists(candidate)) continue;
                try {
                    // A historical purchase may already be settled. Never replay it from a backup.
                    read(candidate, engine);
                    restored = candidate.getFileName().toString();
                    break;
                } catch (IOException | RuntimeException badBackup) {
                    error.addSuppressed(badBackup);
                    if (candidate.equals(recovery)) {
                        Files.copy(recovery, recovery.resolveSibling("queue.recovery.json.corrupt-" + UUID.randomUUID()));
                    }
                }
            }
            endpoint.log("queue.json 无法读取，已进入恢复模式，使用 " + restored
                    + "。原文件和备份已保留，新进度写入 queue.recovery.json。已暂停收费，请停服核对交易并修复 queue.json。", error);
            return null;
        }
    }
    private static Purchase read(Path path, QueueEngine engine) throws IOException {
        JsonObject saved = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        Purchase pending = GSON.fromJson(saved.get("pendingPurchase"), Purchase.class);
        if (pending != null) {
            EconomyWire.validatePayment(pending.payment());
            QueueEngine.validateTrack(pending.track());
            if (pending.requestId() == null || pending.requestId().isBlank() || pending.currency() == null || pending.currency().isBlank()
                    || pending.payment().createdAt() <= 0) throw new IllegalArgumentException("Invalid pending purchase");
        }
        engine.restore(saved);
        return pending;
    }
    void write(String data, boolean changed) throws IOException {
        if (recovering) {
            StateFiles.write(recovery, data);
            return;
        }
        StateFiles.write(primary, data);
        long now = System.nanoTime();
        if (!changed && lastBackup != 0 && now - lastBackup < TimeUnit.MINUTES.toNanos(1)) return;
        try {
            rotate(data);
            lastBackup = now;
            backupFailed = false;
        } catch (IOException error) {
            backupFailed = true;
            // The primary checkpoint already committed, including any payment intent.
            endpoint.log("queue.json 已保存，但轮换备份失败。请检查插件目录的可用空间和写入权限。", error);
        }
    }
    private void rotate(String data) throws IOException {
        // Stage the complete new copy before rotating any existing backups.
        Path next = primary.resolveSibling("queue.json.bak.next");
        StateFiles.write(next, data);
        for (int i = BACKUPS; i > 1; i--) {
            if (Files.exists(backup(i - 1))) Files.move(backup(i - 1), backup(i), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(next, backup(1), StandardCopyOption.REPLACE_EXISTING);
    }
}
