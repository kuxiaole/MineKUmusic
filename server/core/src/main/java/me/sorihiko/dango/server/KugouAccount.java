package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.music.NativeAccount;
import me.sorihiko.dango.protocol.MusicProtocol;

import java.io.IOException;
import java.net.HttpCookie;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

/** Server-side Kugou session saved after QR login, including device id and web login cookies. */
final class KugouAccount {
    record Cookie(String name, String value, String domain, String path, long expires) {}
    record Owner(String playerId, String playerName, String generation) {}
    private static final String FILE = "kugou-account.json";
    private static final String DEVICE_FILE = "kugou-device.txt";
    private static final String OWNER_FILE = "kugou-contribution.json";
    private static final int MAX_FILE_BYTES = 256 * 1024;
    private final String userId, token, deviceId, nickname, fingerprint;
    private final List<Cookie> cookies;

    private KugouAccount(String userId, String token, String deviceId, String nickname, List<Cookie> cookies, String fingerprint) {
        this.userId = userId; this.token = token; this.deviceId = deviceId; this.nickname = nickname;
        this.cookies = List.copyOf(cookies); this.fingerprint = fingerprint;
    }
    String userId() { return userId; }
    String token() { return token; }
    String deviceId() { return deviceId; }
    String nickname() { return nickname; }
    String fingerprint() { return fingerprint; }
    List<Cookie> cookies() { return cookies; }
    String cookie(String name) {
        for (Cookie cookie : cookies) if (cookie.name().equals(name) && !expired(cookie)) return cookie.value();
        return "";
    }
    /** Builds a Cookie header for requests to the given Kugou host. */
    String cookieHeader(String host) {
        String normalized = host.toLowerCase(Locale.ROOT);
        List<String> parts = new ArrayList<>();
        for (Cookie cookie : cookies) {
            if (expired(cookie)) continue;
            String domain = cookie.domain() == null ? "" : cookie.domain().toLowerCase(Locale.ROOT);
            if (domain.startsWith(".")) domain = domain.substring(1);
            if (!domain.isEmpty() && !normalized.equals(domain) && !normalized.endsWith("." + domain)) continue;
            parts.add(cookie.name() + "=" + cookie.value());
        }
        return String.join("; ", parts);
    }
    private static boolean expired(Cookie cookie) {
        return cookie.expires() > 0 && cookie.expires() <= System.currentTimeMillis();
    }
    static KugouAccount load(Path directory) {
        try {
            Path file = directory.resolve(FILE);
            if (!Files.isRegularFile(file)) return null;
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length > MAX_FILE_BYTES) return null;
            JsonObject root = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!"kugou".equals(MusicProtocol.string(root, "source", ""))) return null;
            String userId = MusicProtocol.string(root, "userId", "").strip();
            String token = MusicProtocol.string(root, "token", "").strip();
            String deviceId = MusicProtocol.string(root, "deviceId", "").strip();
            String nickname = MusicProtocol.string(root, "nickname", "").strip();
            if (userId.isEmpty() || deviceId.isEmpty()) return null;
            List<Cookie> cookies = new ArrayList<>();
            if (root.has("cookies") && root.get("cookies").isJsonArray()) {
                for (JsonElement element : root.getAsJsonArray("cookies")) {
                    if (!element.isJsonObject()) continue;
                    JsonObject row = element.getAsJsonObject();
                    String name = MusicProtocol.string(row, "name", "");
                    String value = MusicProtocol.string(row, "value", "");
                    if (name.isEmpty() || value.isEmpty()) continue;
                    cookies.add(new Cookie(name, value, MusicProtocol.string(row, "domain", ""),
                            MusicProtocol.string(row, "path", "/"),
                            MusicProtocol.number(row, "expires", 0)));
                }
            }
            if (token.isEmpty()) for (Cookie cookie : cookies) if (cookie.name().equals("t")) token = cookie.value();
            if (token.isEmpty()) return null;
            return new KugouAccount(userId, token, deviceId, nickname, cookies, md5Hex(bytes));
        } catch (Exception ignored) {
            return null;
        }
    }
    static boolean exists(Path directory) { return load(directory) != null; }
    /** Snapshot state without exposing credentials: missing when absent, invalid when unreadable or incomplete. */
    static String state(Path directory) {
        if (!Files.isRegularFile(directory.resolve(FILE))) return "missing";
        return load(directory) != null ? "valid" : "invalid";
    }
    /** Contributors can share whenever no usable account is active; admins can still replace one through /music login. */
    static boolean canShare(Path directory) { return !"valid".equals(state(directory)); }
    /** The player who shared the current account, invalidated when the account file changes. */
    static Owner owner(Path directory) {
        try {
            Path file = directory.resolve(OWNER_FILE);
            if (!Files.isRegularFile(file) || Files.size(file) > 16 * 1024) return null;
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            String playerId = MusicProtocol.string(root, "playerId", "");
            String playerName = MusicProtocol.string(root, "playerName", "");
            String generation = MusicProtocol.string(root, "generation", "");
            if (playerId.isEmpty() || !generation.equals(generation(directory))) return null;
            return new Owner(playerId, playerName, generation);
        } catch (Exception ignored) { return null; }
    }
    static void saveOwner(Path directory, String playerId, String playerName) throws IOException {
        if (playerId == null || playerId.isEmpty()) throw new IOException("Invalid contributor");
        JsonObject root = new JsonObject();
        root.addProperty("playerId", playerId);
        root.addProperty("playerName", playerName == null ? "" : playerName);
        root.addProperty("generation", generation(directory));
        StateFiles.write(directory.resolve(OWNER_FILE), root.toString());
    }
    static void clearOwner(Path directory) throws IOException { Files.deleteIfExists(directory.resolve(OWNER_FILE)); }
    static void remove(Path directory) throws IOException {
        Files.deleteIfExists(directory.resolve(OWNER_FILE));
        Files.deleteIfExists(directory.resolve(FILE));
    }
    static void save(Path directory, NativeAccount account) throws IOException {
        if (!"kugou".equals(account.getSource().getKey())) throw new IOException("Wrong Kugou login source");
        String userId = account.getUserId() == null ? "" : account.getUserId().strip();
        String token = account.getToken() == null ? "" : account.getToken().strip();
        String deviceId = account.getDeviceId() == null ? "" : account.getDeviceId().strip();
        if (userId.isEmpty() || token.isEmpty() || deviceId.isEmpty()) throw new IOException("Invalid Kugou login");
        JsonArray rows = new JsonArray();
        long now = System.currentTimeMillis();
        for (HttpCookie cookie : account.getCookies().getCookieStore().getCookies()) {
            if (cookie.hasExpired() || cookie.getName().isEmpty() || cookie.getValue() == null || cookie.getValue().isEmpty()) continue;
            JsonObject row = new JsonObject();
            row.addProperty("name", cookie.getName()); row.addProperty("value", cookie.getValue());
            row.addProperty("domain", cookie.getDomain() == null ? ".kugou.com" : cookie.getDomain());
            row.addProperty("path", cookie.getPath() == null ? "/" : cookie.getPath());
            row.addProperty("expires", cookie.getMaxAge() < 0 ? 0 : now + cookie.getMaxAge() * 1000L);
            rows.add(row);
        }
        if (rows.isEmpty()) throw new IOException("Invalid Kugou login");
        JsonObject root = new JsonObject();
        root.addProperty("source", "kugou"); root.addProperty("userId", userId); root.addProperty("token", token);
        root.addProperty("deviceId", deviceId); root.addProperty("nickname", account.getNickname() == null ? "" : account.getNickname());
        root.add("cookies", rows);
        Files.createDirectories(directory);
        Path target = directory.resolve(FILE), temporary = Files.createTempFile(directory, "kugou-account-", ".tmp");
        try {
            Files.writeString(temporary, root.toString(), StandardCharsets.UTF_8);
            try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }
    /** Changes whenever the stored Kugou account changes, used to invalidate prepared audio. */
    static String generation(Path directory) {
        try {
            Path file = directory.resolve(FILE);
            if (!Files.isRegularFile(file)) return "";
            return md5Hex(Files.readAllBytes(file));
        } catch (Exception ignored) { return ""; }
    }
    /** Stable random device identity for anonymous catalog requests and QR login. */
    static String device(Path directory) {
        try {
            Path file = directory.resolve(DEVICE_FILE);
            if (Files.isRegularFile(file)) {
                String value = Files.readString(file, StandardCharsets.US_ASCII).strip().toLowerCase(Locale.ROOT);
                if (value.matches("[0-9a-f]{32}")) return value;
            }
            byte[] random = new byte[16]; new SecureRandom().nextBytes(random);
            StringBuilder value = new StringBuilder();
            for (byte b : random) value.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            Files.createDirectories(directory);
            Path temporary = Files.createTempFile(directory, "kugou-device-", ".tmp");
            try {
                Files.writeString(temporary, value.toString(), StandardCharsets.US_ASCII);
                try { Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException e) { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING); }
            } finally { Files.deleteIfExists(temporary); }
            return value.toString();
        } catch (Exception ignored) {
            return UUID.randomUUID().toString().replace("-", "").toLowerCase(Locale.ROOT);
        }
    }
    private static String md5Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(bytes);
            StringBuilder out = new StringBuilder();
            for (byte b : digest) out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            return out.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
