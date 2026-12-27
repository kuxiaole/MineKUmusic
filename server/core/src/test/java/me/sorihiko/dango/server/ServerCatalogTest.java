package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.protocol.MusicProtocol.Track;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

class ServerCatalogTest {
    @TempDir Path directory;
    private final List<MusicServer> instances = new ArrayList<>();
    @AfterEach void awaitShutdown() throws Exception {
        for (MusicServer server : instances) { server.close(); server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS); }
    }
    private static final class Wire implements MusicServer.Endpoint {
        final Map<UUID, List<JsonObject>> messages = new HashMap<>();
        final Map<UUID, MusicProtocol.Assembler> assemblers = new HashMap<>();
        final List<String> announcements = new CopyOnWriteArrayList<>();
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
        @Override public void announce(net.kyori.adventure.text.Component content) { announcements.add(MusicChat.plain(content)); }
        @Override public void votePrompt(UUID player, String text, String command) { }
        @Override public void log(String message, Throwable error) { errors.add(error); }
        synchronized List<JsonObject> of(UUID id, String type) {
            return messages.getOrDefault(id, List.of()).stream().filter(m -> m.get("type").getAsString().equals(type)).toList();
        }
        synchronized JsonObject last(UUID id, String type) { return of(id, type).getLast().getAsJsonObject("body"); }
        synchronized JsonObject result(UUID id, String rid) {
            return of(id, "result").stream().filter(m -> m.get("requestId").getAsString().equals(rid))
                    .map(m -> m.getAsJsonObject("body")).findFirst().orElse(null);
        }
    }
    private MusicServer.Peer peer(String name, boolean admin) { return new MusicServer.Peer(UUID.randomUUID(), name, true, true, true, admin); }
    private static Track track(long id) { return new Track(id, "Song " + id, List.of("Artist"), 180000, ""); }
    private MusicProvider provider(boolean catalog) {
        return new MusicProvider() {
            @Override public List<String> sources() { return List.of("netease", "qq"); }
            @Override public boolean supportsCatalog(String source) { return catalog; }
            @Override public Search search(String query, int page, int pageSize) { return new Search(List.of(), false); }
            @Override public Audio resolve(long id) {
                if (id == 601) throw new IllegalStateException("Song not found");
                return new Audio(track(id), "https://example.invalid/" + id + ".mp3", "", "");
            }
            @Override public Catalog catalog(String source, String kind, int page) {
                if (kind.equals("charts")) return new Catalog(List.of(new MusicProvider.Playlist("101", source + " chart", "", 2, "Group")), false);
                if (kind.equals("playlists")) {
                    return new Catalog(page == 0 ? List.of(new MusicProvider.Playlist("202", source + " playlist", "", 5, "")) : List.of(), page == 0);
                }
                throw new IllegalArgumentException("Invalid playlist");
            }
            @Override public PlaylistPage playlist(String source, String kind, String id, int page, int pageSize) {
                if (id.equals("998")) throw new IllegalStateException("Playlist not found");
                if (id.equals("101")) return new PlaylistPage("101", "Chart", "", 3, page == 0 ? List.of(track(301), track(302)) : List.of(track(303)), page == 0);
                return new PlaylistPage(id, "Playlist", "", 4, List.of(track(401), track(402), track(403), track(404)), false);
            }
            @Override public List<Track> playlistTracks(String source, String kind, String id, int limit) {
                if (id.equals("997")) return List.of(track(601), track(602));
                if (id.equals("996")) return List.of(track(501), track(502), track(501), track(99));
                return List.of(track(701), track(702), track(703), track(704), track(705));
            }
        };
    }
    private MusicServer server(Wire wire, ServerConfig config, MusicProvider provider) throws Exception {
        MusicServer server = new MusicServer(directory, config, provider, wire);
        instances.add(server);
        return server;
    }
    private ServerConfig config(int playerLimit, int queueLimit, int batchLimit, boolean batchEnabled, boolean adminOnly) {
        return new ServerConfig("test-network", "Fixture channel", playerLimit, queueLimit, 0, 1, false, new java.math.BigDecimal("10"), "KU\u5e01",
                false, "", List.of(), 30, 2, batchEnabled, adminOnly, batchLimit);
    }
    private void send(MusicServer server, MusicServer.Peer peer, String type, String rid, JsonObject body) {
        for (byte[] bytes : MusicProtocol.frames(MusicProtocol.message(type, rid, body))) server.receive(peer, bytes);
    }
    private void hello(MusicServer server, MusicServer.Peer peer) {
        JsonObject hello = new JsonObject();
        hello.addProperty("multiSource", true);
        send(server, peer, "hello", UUID.randomUUID().toString(), hello);
    }
    private void join(MusicServer server, MusicServer.Peer peer) {
        send(server, peer, "subscribe", UUID.randomUUID().toString(), new JsonObject());
    }
    private void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "Expected event was not received");
    }
    private JsonObject playlistBody(String source, String kind, String id) {
        JsonObject body = new JsonObject();
        body.addProperty("source", source); body.addProperty("kind", kind); body.addProperty("id", id);
        return body;
    }
    @Test void catalogPagesAndWelcomeCapabilitiesAreExposedSafely() throws Exception {
        Wire wire = new Wire();
        var server = server(wire, config(3, 100, 10, true, false), provider(true));
        var player = peer("Listener", false);
        hello(server, player);
        await(() -> !wire.of(player.id(), "welcome").isEmpty());
        JsonObject welcome = wire.last(player.id(), "welcome");
        assertTrue(welcome.get("catalog").getAsBoolean());
        assertTrue(welcome.get("batchRequest").getAsBoolean());
        assertEquals(10, welcome.get("batchLimit").getAsInt());

        JsonObject charts = new JsonObject(); charts.addProperty("source", "netease"); charts.addProperty("kind", "charts"); charts.addProperty("page", 0);
        send(server, player, "catalog", "charts-1", charts);
        await(() -> wire.result(player.id(), "charts-1") != null && !wire.of(player.id(), "catalogResults").isEmpty());
        JsonObject found = wire.last(player.id(), "catalogResults");
        assertEquals("netease", found.get("source").getAsString());
        assertEquals("charts", found.get("kind").getAsString());
        JsonObject item = found.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals("101", item.get("id").getAsString());
        assertEquals("netease chart", item.get("name").getAsString());
        assertEquals("Group", item.get("group").getAsString());
        assertTrue(wire.result(player.id(), "charts-1").get("ok").getAsBoolean());

        JsonObject playlists = new JsonObject(); playlists.addProperty("source", "qq"); playlists.addProperty("kind", "playlists"); playlists.addProperty("page", 0);
        send(server, player, "catalog", "playlists-1", playlists);
        await(() -> wire.result(player.id(), "playlists-1") != null);
        assertTrue(wire.last(player.id(), "catalogResults").get("hasNext").getAsBoolean());
        assertEquals("202", wire.last(player.id(), "catalogResults").getAsJsonArray("items").get(0).getAsJsonObject().get("id").getAsString());

        JsonObject page = playlistBody("netease", "charts", "101");
        send(server, player, "playlist", "playlist-1", page);
        await(() -> wire.result(player.id(), "playlist-1") != null && !wire.of(player.id(), "playlistTracks").isEmpty());
        JsonObject played = wire.last(player.id(), "playlistTracks");
        assertEquals("Chart", played.get("name").getAsString());
        assertEquals(2, played.getAsJsonArray("tracks").size());
        assertTrue(played.get("hasNext").getAsBoolean());
        assertEquals(0, played.get("page").getAsInt());

        page.addProperty("page", 1);
        send(server, player, "playlist", "playlist-2", page);
        await(() -> wire.result(player.id(), "playlist-2") != null);
        assertEquals(303, wire.last(player.id(), "playlistTracks").getAsJsonArray("tracks").get(0).getAsJsonObject().get("id").getAsLong());
        assertFalse(wire.last(player.id(), "playlistTracks").get("hasNext").getAsBoolean());

        send(server, player, "playlist", "missing-1", playlistBody("netease", "charts", "998"));
        await(() -> wire.result(player.id(), "missing-1") != null);
        assertFalse(wire.result(player.id(), "missing-1").get("ok").getAsBoolean());
        assertEquals("Playlist not found", wire.result(player.id(), "missing-1").get("message").getAsString());

        JsonObject invalid = new JsonObject(); invalid.addProperty("source", "netease"); invalid.addProperty("kind", "bad"); invalid.addProperty("page", 0);
        send(server, player, "catalog", "bad-1", invalid);
        await(() -> wire.result(player.id(), "bad-1") != null);
        assertFalse(wire.result(player.id(), "bad-1").get("ok").getAsBoolean());
        assertEquals("Invalid playlist", wire.result(player.id(), "bad-1").get("message").getAsString());
        assertTrue(wire.errors.isEmpty(), wire.errors.toString());
    }
    @Test void providerWithoutCatalogKeepsOldClientFlowUnchanged() throws Exception {
        Wire wire = new Wire();
        var server = server(wire, config(3, 100, 10, true, false), provider(false));
        var player = peer("Listener", false);
        hello(server, player);
        await(() -> !wire.of(player.id(), "welcome").isEmpty());
        JsonObject welcome = wire.last(player.id(), "welcome");
        assertFalse(welcome.get("catalog").getAsBoolean());
        assertFalse(welcome.get("batchRequest").getAsBoolean());
        JsonObject body = new JsonObject(); body.addProperty("source", "netease"); body.addProperty("kind", "charts"); body.addProperty("page", 0);
        send(server, player, "catalog", "old-1", body);
        await(() -> wire.result(player.id(), "old-1") != null);
        assertFalse(wire.result(player.id(), "old-1").get("ok").getAsBoolean());
        assertTrue(wire.of(player.id(), "catalogResults").isEmpty());
        assertTrue(wire.errors.isEmpty(), wire.errors.toString());
    }
    @Test void batchAddsLimitedSongsSkipsCurrentDuplicatesAndAnnouncesOnce() throws Exception {
        Wire wire = new Wire();
        var server = server(wire, config(1, 10, 3, true, false), provider(true));
        var player = peer("Requester", false);
        hello(server, player); join(server, player);
        JsonObject single = new JsonObject(); single.addProperty("songId", 701);
        send(server, player, "request", "single-1", single);
        await(() -> !wire.of(player.id(), "audio").isEmpty());
        assertEquals(701, wire.last(player.id(), "audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsLong());
        int announcements = wire.announcements.size();

        send(server, player, "batchRequest", "batch-1", playlistBody("netease", "playlists", "888"));
        await(() -> wire.result(player.id(), "batch-1") != null);
        JsonObject result = wire.result(player.id(), "batch-1");
        assertTrue(result.get("ok").getAsBoolean());
        assertEquals(3, result.get("added").getAsInt());
        assertEquals(1, result.get("skipped").getAsInt());
        assertEquals(0, result.get("failed").getAsInt());
        assertEquals(announcements + 1, wire.announcements.size());
        assertTrue(wire.announcements.getLast().contains("3"));
        await(() -> wire.last(player.id(), "snapshot").get("queueSize").getAsInt() == 3);
        JsonObject queue = new JsonObject(); queue.addProperty("page", 0);
        send(server, player, "queue", "queue-1", queue);
        await(() -> !wire.of(player.id(), "queuePage").isEmpty());
        List<Long> ids = new ArrayList<>();
        for (JsonElement entry : wire.last(player.id(), "queuePage").getAsJsonArray("entries")) ids.add(entry.getAsJsonObject().getAsJsonObject("track").get("id").getAsLong());
        assertEquals(List.of(702L, 703L, 704L), ids);
        assertTrue(wire.errors.isEmpty(), wire.errors.toString());
    }
    @Test void batchCountsResolutionFailuresAndRejectsWhenNothingRemains() throws Exception {
        Wire wire = new Wire();
        var server = server(wire, config(3, 10, 3, true, false), provider(true));
        var player = peer("Requester", false);
        hello(server, player); join(server, player);
        send(server, player, "batchRequest", "batch-fail", playlistBody("netease", "playlists", "997"));
        await(() -> wire.result(player.id(), "batch-fail") != null);
        JsonObject first = wire.result(player.id(), "batch-fail");
        assertTrue(first.get("ok").getAsBoolean());
        assertEquals(1, first.get("added").getAsInt());
        assertEquals(1, first.get("failed").getAsInt());
        await(() -> wire.last(player.id(), "audio").get("current").isJsonNull() == false);
        assertEquals(602, wire.last(player.id(), "audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsLong());

        send(server, player, "batchRequest", "batch-again", playlistBody("netease", "playlists", "997"));
        await(() -> wire.result(player.id(), "batch-again") != null);
        JsonObject second = wire.result(player.id(), "batch-again");
        assertFalse(second.get("ok").getAsBoolean());
        assertEquals("No songs from this playlist can be added", second.get("message").getAsString());
        assertTrue(wire.errors.isEmpty(), wire.errors.toString());
    }
    @Test void batchPermissionAndAdminOptionsAreEnforced() throws Exception {
        Wire disabled = new Wire();
        var server = server(disabled, config(3, 10, 3, false, false), provider(true));
        var player = peer("Player", false);
        hello(server, player); await(() -> !disabled.of(player.id(), "welcome").isEmpty()); join(server, player);
        assertFalse(disabled.last(player.id(), "welcome").get("batchRequest").getAsBoolean());
        send(server, player, "batchRequest", "disabled-1", playlistBody("netease", "playlists", "888"));
        await(() -> disabled.result(player.id(), "disabled-1") != null);
        assertEquals("Playlist batch requests are disabled", disabled.result(player.id(), "disabled-1").get("message").getAsString());
        assertTrue(disabled.errors.isEmpty(), disabled.errors.toString());

        Path adminDir = Files.createDirectories(directory.resolve("admin-only"));
        Wire adminWire = new Wire();
        var adminServer = new MusicServer(adminDir, config(3, 10, 3, true, true), provider(true), adminWire);
        instances.add(adminServer);
        var plain = peer("Player", false);
        var admin = peer("Admin", true);
        hello(adminServer, plain); await(() -> !adminWire.of(plain.id(), "welcome").isEmpty()); join(adminServer, plain);
        assertFalse(adminWire.last(plain.id(), "welcome").get("batchRequest").getAsBoolean());
        send(adminServer, plain, "batchRequest", "denied-1", playlistBody("netease", "playlists", "888"));
        await(() -> adminWire.result(plain.id(), "denied-1") != null);
        assertFalse(adminWire.result(plain.id(), "denied-1").get("ok").getAsBoolean());
        assertEquals("Only administrators can add a whole playlist to the queue", adminWire.result(plain.id(), "denied-1").get("message").getAsString());
        hello(adminServer, admin); await(() -> !adminWire.of(admin.id(), "welcome").isEmpty()); join(adminServer, admin);
        assertTrue(adminWire.last(admin.id(), "welcome").get("batchRequest").getAsBoolean());
        send(adminServer, admin, "batchRequest", "allowed-1", playlistBody("netease", "playlists", "888"));
        await(() -> adminWire.result(admin.id(), "allowed-1") != null);
        assertTrue(adminWire.result(admin.id(), "allowed-1").get("ok").getAsBoolean());
        assertTrue(adminWire.errors.isEmpty(), adminWire.errors.toString());
    }
    @Test void paidRequestsDisableBatchAndQueueLimitStopsIt() throws Exception {
        Path paidDir = Files.createDirectories(directory.resolve("paid"));
        Wire paidWire = new Wire();
        ServerConfig paid = new ServerConfig("test-network", "Fixture channel", 3, 10, 0, 1, true, new java.math.BigDecimal("2"), "KU\u5e01",
                false, "", List.of(), 30, 2, true, false, 5);
        var paidServer = new MusicServer(paidDir, paid, provider(true), paidWire);
        instances.add(paidServer);
        var player = peer("Player", false);
        hello(paidServer, player); await(() -> !paidWire.of(player.id(), "welcome").isEmpty()); join(paidServer, player);
        assertFalse(paidWire.last(player.id(), "welcome").get("batchRequest").getAsBoolean());
        send(paidServer, player, "batchRequest", "paid-1", playlistBody("netease", "playlists", "888"));
        await(() -> paidWire.result(player.id(), "paid-1") != null);
        assertFalse(paidWire.result(player.id(), "paid-1").get("ok").getAsBoolean());
        assertEquals("Playlist batch requests are unavailable when paid requests are enabled",
                paidWire.result(player.id(), "paid-1").get("message").getAsString());
        assertTrue(paidWire.errors.isEmpty(), paidWire.errors.toString());

        Path roomDir = Files.createDirectories(directory.resolve("room"));
        Wire roomWire = new Wire();
        var roomServer = new MusicServer(roomDir, config(10, 2, 5, true, false), provider(true), roomWire);
        instances.add(roomServer);
        var listener = peer("Listener", false);
        hello(roomServer, listener); join(roomServer, listener);
        for (int i = 0; i < 3; i++) {
            String rid = "fill-" + i;
            JsonObject song = new JsonObject(); song.addProperty("songId", 701 + i);
            send(roomServer, listener, "request", rid, song);
            await(() -> roomWire.result(listener.id(), rid) != null && roomWire.result(listener.id(), rid).get("ok").getAsBoolean());
        }
        await(() -> roomWire.of(listener.id(), "audio").size() == 1);
        send(roomServer, listener, "batchRequest", "full-1", playlistBody("netease", "playlists", "888"));
        await(() -> roomWire.result(listener.id(), "full-1") != null);
        assertFalse(roomWire.result(listener.id(), "full-1").get("ok").getAsBoolean());
        assertEquals("The queue is full", roomWire.result(listener.id(), "full-1").get("message").getAsString());
        assertTrue(roomWire.errors.isEmpty(), roomWire.errors.toString());
    }


    @Test void clientBatchSongsDeduplicatesResolvesAndAnnouncesOnce() throws Exception {
        Wire wire = new Wire();
        var server = server(wire, config(1, 10, 4, true, false), provider(true));
        var player = peer("Requester", false);
        hello(server, player); join(server, player);
        JsonObject body = new JsonObject();
        body.add("tracks", MusicProtocol.GSON.toJsonTree(List.of(
                new MusicProtocol.SongRef("netease", "701"), new MusicProtocol.SongRef("netease", "702"),
                new MusicProtocol.SongRef("netease", "701"), new MusicProtocol.SongRef("netease", "601"),
                new MusicProtocol.SongRef("netease", "703"))));
        send(server, player, "batchSongs", "songs-1", body);
        await(() -> wire.result(player.id(), "songs-1") != null);
        JsonObject result = wire.result(player.id(), "songs-1");
        assertTrue(result.get("ok").getAsBoolean());
        assertEquals(3, result.get("added").getAsInt());
        assertEquals(1, result.get("skipped").getAsInt());
        assertEquals(1, result.get("failed").getAsInt());
        await(() -> wire.last(player.id(), "snapshot").get("queueSize").getAsInt() == 2);
        await(() -> !wire.of(player.id(), "audio").isEmpty());
        assertEquals(701, wire.last(player.id(), "audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsLong());
        assertEquals(1, wire.announcements.size());
        assertTrue(wire.errors.isEmpty(), wire.errors.toString());
    }

    @Test void unlimitedBatchAndQueueLimitsAcceptLargeClientPlaylists() throws Exception {
        Wire wire = new Wire();
        var server = server(wire, config(-1, -1, -1, true, false), provider(true));
        var player = peer("Requester", false);
        hello(server, player); await(() -> !wire.of(player.id(), "welcome").isEmpty());
        assertEquals(-1, wire.last(player.id(), "welcome").get("batchLimit").getAsInt());
        join(server, player);
        List<MusicProtocol.SongRef> refs = new ArrayList<>();
        for (int i = 0; i < 150; i++) refs.add(new MusicProtocol.SongRef("netease", Integer.toString(1000 + i)));
        JsonObject body = new JsonObject();
        body.add("tracks", MusicProtocol.GSON.toJsonTree(refs));
        send(server, player, "batchSongs", "songs-many", body);
        await(() -> wire.result(player.id(), "songs-many") != null);
        JsonObject result = wire.result(player.id(), "songs-many");
        assertTrue(result.get("ok").getAsBoolean());
        assertEquals(150, result.get("added").getAsInt());
        assertEquals(0, result.get("failed").getAsInt());
        await(() -> wire.last(player.id(), "snapshot").get("queueSize").getAsInt() == 149);
        assertTrue(wire.errors.isEmpty(), wire.errors.toString());
    }

    @Test void clientBatchSongsRequiresAnJoinedChannelAndHonorsAdminOnly() throws Exception {
        Wire wire = new Wire();
        var server = server(wire, config(1, 10, 3, true, false), provider(true));
        var player = peer("Requester", false);
        hello(server, player);
        await(() -> !wire.of(player.id(), "welcome").isEmpty());
        JsonObject body = new JsonObject();
        body.add("tracks", MusicProtocol.GSON.toJsonTree(List.of(new MusicProtocol.SongRef("netease", "701"))));
        send(server, player, "batchSongs", "unjoined-1", body);
        await(() -> wire.result(player.id(), "unjoined-1") != null);
        assertFalse(wire.result(player.id(), "unjoined-1").get("ok").getAsBoolean());
        assertEquals("Join the channel before requesting a song", wire.result(player.id(), "unjoined-1").get("message").getAsString());

        Path adminDir = Files.createDirectories(directory.resolve("client-admin-only"));
        Wire adminWire = new Wire();
        var adminServer = new MusicServer(adminDir, config(1, 10, 3, true, true), provider(true), adminWire);
        instances.add(adminServer);
        var plain = peer("Plain", false);
        hello(adminServer, plain); join(adminServer, plain);
        send(adminServer, plain, "batchSongs", "denied-1", body);
        await(() -> adminWire.result(plain.id(), "denied-1") != null);
        assertFalse(adminWire.result(plain.id(), "denied-1").get("ok").getAsBoolean());
        assertEquals("Only administrators can add a whole playlist to the queue",
                adminWire.result(plain.id(), "denied-1").get("message").getAsString());
        assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        assertTrue(adminWire.errors.isEmpty(), adminWire.errors.toString());
    }
}
