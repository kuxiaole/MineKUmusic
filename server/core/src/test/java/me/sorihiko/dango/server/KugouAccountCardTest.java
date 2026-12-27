package me.sorihiko.dango.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import me.sorihiko.dango.music.MusicSource;
import me.sorihiko.dango.music.NativeAccount;
import me.sorihiko.dango.music.ProviderQrLogin;
import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.protocol.MusicProtocol.Track;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.HttpCookie;
import java.net.URI;
import java.net.CookieManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class KugouAccountCardTest {
    @TempDir Path directory;

    private static final class Endpoint implements MusicServer.Endpoint {
        final Map<UUID, List<JsonObject>> messages = new HashMap<>();
        final Map<UUID, MusicProtocol.Assembler> assemblers = new HashMap<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();
        @Override public synchronized void send(UUID id, List<byte[]> frames) {
            try {
                for (byte[] frame : frames) {
                    JsonObject message = assemblers.computeIfAbsent(id, key -> new MusicProtocol.Assembler()).accept(frame);
                    if (message != null) messages.computeIfAbsent(id, key -> new ArrayList<>()).add(message);
                }
            } catch (Exception e) { errors.add(e); }
        }
        @Override public void tell(UUID player, String text) { }
        @Override public void announce(net.kyori.adventure.text.Component content) { }
        @Override public void votePrompt(UUID player, String text, String command) { }
        @Override public void log(String message, Throwable error) { if (error != null) errors.add(error); }
        synchronized List<JsonObject> of(UUID id, String type) {
            return messages.getOrDefault(id, List.of()).stream().filter(m -> m.get("type").getAsString().equals(type)).toList();
        }
        synchronized JsonObject last(UUID id, String type) { return of(id, type).getLast().getAsJsonObject("body"); }
        synchronized JsonObject result(UUID id, String rid) {
            return of(id, "result").stream().filter(m -> m.get("requestId").getAsString().equals(rid))
                    .map(m -> m.getAsJsonObject("body")).findFirst().orElse(null);
        }
    }

    private static NativeAccount account() {
        CookieManager cookies = new CookieManager();
        HttpCookie cookie = new HttpCookie("t", "synthetic-token");
        cookie.setDomain(".kugou.com"); cookie.setPath("/");
        cookies.getCookieStore().add(URI.create("https://www.kugou.com/"), cookie);
        return new NativeAccount(MusicSource.KUGOU, "12345", "Fixture Kugou", "synthetic-token",
                "0123456789abcdef0123456789abcdef", cookies, 2, "", false, null);
    }

    private MusicProvider provider() {
        return new MusicProvider() {
            @Override public List<String> sources() { return List.of("netease", "qq", "kugou"); }
            @Override public boolean supportsCatalog(String source) { return true; }
            @Override public Search search(String query, int page, int pageSize) { return new Search(List.of(), false); }
            @Override public Audio resolve(long id) { return new Audio(new Track(id, "Song", List.of("Artist"), 180000, ""), "https://example.invalid/song.mp3", "", ""); }
        };
    }

    private MusicServer server(Endpoint wire) throws Exception {
        return new MusicServer(directory, new ServerConfig("test-network", "Fixture", 3, 100, 0, 1),
                provider(), wire, EconomyService.UNAVAILABLE, MusicMessages.defaults(),
                account -> AccountMembership.Result.invalid(), source -> new ProviderQrLogin() {
                    @Override public NativeAccount run(Observer observer) {
                        observer.image(new byte[]{1, 2, 3});
                        observer.state("waiting");
                        return account();
                    }
                    @Override public void close() { }
                }, System::currentTimeMillis, true);
    }

    private String hello(MusicServer server, MusicServer.Peer peer) {
        JsonObject body = new JsonObject();
        body.addProperty("multiSource", true);
        body.addProperty("serverLogin", true);
        body.addProperty("accountSharing", true);
        String rid = UUID.randomUUID().toString();
        send(server, peer, "hello", rid, body);
        return rid;
    }

    private void send(MusicServer server, MusicServer.Peer peer, String type, String rid, JsonObject body) {
        for (byte[] bytes : MusicProtocol.frames(MusicProtocol.message(type, rid, body))) server.receive(peer, bytes);
    }

    private void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "Expected event was not received");
    }

    private JsonObject kugouRow(JsonObject snapshot) {
        for (JsonElement element : snapshot.getAsJsonArray("accounts"))
            if ("kugou".equals(element.getAsJsonObject().get("source").getAsString())) return element.getAsJsonObject();
        return null;
    }

    private JsonObject kugouRow(Endpoint wire, UUID id) {
        return kugouRow(wire.last(id, "snapshot"));
    }

    @Test void playersCanShareKugouAndOnlyTheOwnerCanWithdraw() throws Exception {
        Endpoint wire = new Endpoint();
        MusicServer server = server(wire);
        try {
            MusicServer.Peer owner = new MusicServer.Peer(UUID.randomUUID(), "Sharer", true, true, true, false);
            MusicServer.Peer other = new MusicServer.Peer(UUID.randomUUID(), "Other", true, true, true, false);
            String first = hello(server, owner); String second = hello(server, other);
            await(() -> wire.of(owner.id(), "snapshot").stream().anyMatch(m -> first.equals(m.get("requestId").getAsString())));
            JsonObject initial = kugouRow(wire, owner.id());
            assertNotNull(initial);
            assertEquals("missing", initial.get("state").getAsString());
            assertEquals("", initial.get("generation").getAsString());
            assertEquals("", initial.get("contributorName").getAsString());
            assertFalse(initial.get("ownContribution").getAsBoolean());
            assertTrue(initial.get("canShare").getAsBoolean());
            assertFalse(initial.get("canRemove").getAsBoolean());
            assertFalse(initial.get("free").getAsBoolean());

            JsonObject share = new JsonObject(); share.addProperty("source", "kugou"); share.addProperty("generation", "");
            send(server, owner, "contributeAccount", "share-1", share);
            await(() -> wire.result(owner.id(), "share-1") != null);
            assertTrue(wire.result(owner.id(), "share-1").get("ok").getAsBoolean());
            await(() -> wire.of(owner.id(), "serverLogin").stream().anyMatch(m -> {
                JsonObject body = m.getAsJsonObject("body");
                return "kugou".equals(body.get("source").getAsString()) && body.get("shared").getAsBoolean()
                        && "success".equals(body.get("state").getAsString());
            }));
            await(() -> {
                JsonObject row = kugouRow(wire, owner.id());
                return row != null && "valid".equals(row.get("state").getAsString());
            });
            JsonObject shared = kugouRow(wire, owner.id());
            String generation = shared.get("generation").getAsString();
            assertFalse(generation.isEmpty());
            assertEquals("Sharer", shared.get("contributorName").getAsString());
            assertTrue(shared.get("ownContribution").getAsBoolean());
            assertFalse(shared.get("canShare").getAsBoolean());
            assertTrue(shared.get("canRemove").getAsBoolean());
            assertTrue(shared.get("free").getAsBoolean());
            assertTrue(Files.isRegularFile(directory.resolve("kugou-account.json")));
            assertTrue(Files.isRegularFile(directory.resolve("kugou-contribution.json")));

            await(() -> wire.of(other.id(), "snapshot").stream().anyMatch(m -> !second.equals(m.get("requestId").getAsString())));
            await(() -> {
                JsonObject row = kugouRow(wire, other.id());
                return row != null && "valid".equals(row.get("state").getAsString());
            });
            JsonObject seenByOther = kugouRow(wire, other.id());
            assertEquals("Sharer", seenByOther.get("contributorName").getAsString());
            assertFalse(seenByOther.get("ownContribution").getAsBoolean());
            assertFalse(seenByOther.get("canShare").getAsBoolean());
            assertFalse(seenByOther.get("canRemove").getAsBoolean());
            assertFalse(seenByOther.get("free").getAsBoolean());

            JsonObject withdraw = new JsonObject();
            withdraw.addProperty("source", "kugou"); withdraw.addProperty("generation", generation);
            send(server, other, "withdrawAccount", "withdraw-other", withdraw);
            await(() -> wire.result(other.id(), "withdraw-other") != null);
            assertFalse(wire.result(other.id(), "withdraw-other").get("ok").getAsBoolean());
            assertEquals("You can only withdraw your own shared music account.",
                    wire.result(other.id(), "withdraw-other").get("message").getAsString());

            send(server, other, "contributeAccount", "share-other", share);
            await(() -> wire.result(other.id(), "share-other") != null);
            assertFalse(wire.result(other.id(), "share-other").get("ok").getAsBoolean());
            assertEquals("The server music account has changed. Please refresh.",
                    wire.result(other.id(), "share-other").get("message").getAsString());

            send(server, owner, "withdrawAccount", "withdraw-owner", withdraw);
            await(() -> wire.result(owner.id(), "withdraw-owner") != null);
            assertTrue(wire.result(owner.id(), "withdraw-owner").get("ok").getAsBoolean());
            await(() -> {
                JsonObject row = kugouRow(wire, owner.id());
                return row != null && "missing".equals(row.get("state").getAsString());
            });
            assertFalse(Files.exists(directory.resolve("kugou-account.json")));
            assertFalse(Files.exists(directory.resolve("kugou-contribution.json")));
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        } finally {
            server.close(); server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test void adminCanShareAndRemoveKugou() throws Exception {
        Endpoint wire = new Endpoint();
        MusicServer server = server(wire);
        try {
            MusicServer.Peer admin = new MusicServer.Peer(UUID.randomUUID(), "Admin", true, true, true, true);
            hello(server, admin);
            await(() -> !wire.of(admin.id(), "snapshot").isEmpty());
            JsonObject share = new JsonObject(); share.addProperty("source", "kugou"); share.addProperty("generation", "");
            send(server, admin, "contributeAccount", "share-admin", share);
            await(() -> wire.result(admin.id(), "share-admin") != null);
            assertTrue(wire.result(admin.id(), "share-admin").get("ok").getAsBoolean());
            await(() -> {
                JsonObject row = kugouRow(wire, admin.id());
                return row != null && "valid".equals(row.get("state").getAsString());
            });
            assertTrue(kugouRow(wire, admin.id()).get("canRemove").getAsBoolean());
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        } finally {
            server.close(); server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }
}
