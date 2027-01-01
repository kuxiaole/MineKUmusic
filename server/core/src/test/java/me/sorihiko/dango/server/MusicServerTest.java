package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.protocol.MusicProtocol.Track;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

class MusicServerTest {
    @TempDir Path directory;
    private final List<MusicServer> instances = new ArrayList<>();
    private MusicServer track(MusicServer server) {
        instances.add(server);
        return server;
    }
    @AfterEach void awaitShutdown() throws Exception {
        for (MusicServer server : instances) {
            server.close();
            server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }
    private static final class Wire implements MusicServer.Endpoint {
        record Chat(UUID player, String text) {}
        record Prompt(UUID player, String text, String command) {}
        final Map<UUID, List<JsonObject>> messages = new ConcurrentHashMap<>();
        final Map<UUID, MusicProtocol.Assembler> assemblers = new ConcurrentHashMap<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();
        final List<Chat> chat = new CopyOnWriteArrayList<>();
        final List<Prompt> prompts = new CopyOnWriteArrayList<>();
        final List<Component> announcements = new CopyOnWriteArrayList<>();
        boolean failAnnouncements;
        @Override public void send(UUID id, List<byte[]> frames) {
            try {
                for (byte[] frame : frames) {
                    JsonObject message = assemblers.computeIfAbsent(id, key -> new MusicProtocol.Assembler()).accept(frame);
                    if (message != null) messages.computeIfAbsent(id, key -> new CopyOnWriteArrayList<>()).add(message);
                }
            } catch (Exception e) { errors.add(e); }
        }
        @Override public void tell(UUID id, String text) { chat.add(new Chat(id, text)); }
        @Override public void announce(Component content) {
            if (failAnnouncements) throw new IllegalStateException("Synthetic announcement delivery failure");
            announcements.add(content);
        }
        @Override public void votePrompt(UUID id, String text, String command) { prompts.add(new Prompt(id, text, command)); }
        @Override public void log(String text, Throwable error) { errors.add(error); }
        List<JsonObject> of(UUID id, String type) { return messages.getOrDefault(id, List.of()).stream().filter(m -> m.get("type").getAsString().equals(type)).toList(); }
        JsonObject last(UUID id, String type) { return of(id, type).getLast().getAsJsonObject("body"); }
    }
    private MusicServer.Peer peer(String name) { return new MusicServer.Peer(UUID.randomUUID(), name, true, true, true, false); }
    private MusicProvider provider() {
        return new MusicProvider() {
            @Override public Search search(String query, int page, int pageSize) { return new Search(List.of(track(100 + page)), page == 0); }
            @Override public Audio resolve(long id) { return new Audio(track(id), "https://example.invalid/synthetic-test.mp3", "[00:01.00]Synthetic test lyrics", ""); }
            private Track track(long id) { return new Track(id, "Synthetic test song", List.of("Fixture artist"), 180000, ""); }
        };
    }
    private MusicServer server(Wire wire) throws Exception { return track(new MusicServer(directory, new ServerConfig("test-network", "Fixture channel", 3, 100, 0, 1), provider(), wire)); }
    private void send(MusicServer server, MusicServer.Peer peer, String type, String rid, JsonObject body) {
        for (byte[] bytes : MusicProtocol.frames(MusicProtocol.message(type, rid, body))) server.receive(peer, bytes);
    }
    private void send(MusicServer server, MusicServer.Peer peer, String type) { send(server, peer, type, UUID.randomUUID().toString(), new JsonObject()); }
    private void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "Expected music event was not received");
    }
    @Test void historyAndQueuePagesAreOnDemandAndDoNotExposeTransactions() throws Exception {
        var engine = new QueueEngine(System::nanoTime, 100, 100, 0);
        engine.subscribe("id");
        for (int i = 1; i <= 45; i++) {
            engine.addAccepted("payment-" + i, "sensitive-uuid", "Alice", provider().resolve(i).track());
            if (i <= 23) {
                engine.selectNext();
                engine.ready();
                engine.skip();
            }
        }
        engine.selectNext();
        engine.pause(true);
        Files.writeString(directory.resolve("queue.json"), engine.save().toString());
        Wire wire = new Wire();
        var listener = peer("Listener");
        try (MusicServer server = server(wire)) {
            send(server, listener, "hello");
            await(() -> !wire.of(listener.id(), "snapshot").isEmpty());
            assertTrue(wire.last(listener.id(), "welcome").get("history").getAsBoolean());
            assertFalse(wire.last(listener.id(), "snapshot").has("history"));
            assertTrue(wire.of(listener.id(), "historyPage").isEmpty());
            JsonObject page = new JsonObject();
            page.addProperty("page", 1);
            send(server, listener, "history", "history-2", page);
            send(server, listener, "queue", "queue-2", page);
            await(() -> !wire.of(listener.id(), "queuePage").isEmpty());
            var history = wire.last(listener.id(), "historyPage");
            assertEquals(23, history.get("total").getAsInt());
            assertEquals(3, history.getAsJsonArray("entries").size());
            assertEquals(3, history.getAsJsonArray("entries").get(0).getAsJsonObject().getAsJsonObject("track").get("id").getAsInt());
            assertFalse(history.toString().contains("payment-"));
            assertFalse(history.toString().contains("sensitive-uuid"));
            assertEquals(3600000L, wire.last(listener.id(), "queuePage").get("beforePageMs").getAsLong());
            server.command(listener, new String[]{"queue", "2"});
            server.command(listener, new String[]{"history", "3"});
            await(() -> wire.chat.stream().anyMatch(line -> line.text.contains("重新点歌")));
            assertTrue(wire.chat.stream().anyMatch(line -> line.text.contains("恢复后约等 1:03:00")));
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void diagnosticsRequireAdminAndReportRealSamplesWithoutAudioOrIdentifiers() throws Exception {
        Wire wire = new Wire();
        var listener = peer("Listener");
        try (MusicServer server = server(wire)) {
            server.command(listener, new String[]{"diagnose"});
            await(() -> wire.chat.stream().anyMatch(line -> line.text.contains("没有权限")));
            send(server, listener, "hello");
            send(server, listener, "subscribe");
            var song = new JsonObject();
            song.addProperty("songId", 42);
            send(server, listener, "request", "test", song);
            await(() -> !wire.of(listener.id(), "audio").isEmpty());
            server.command(MusicServer.console(), new String[]{"diagnose"}, MusicCommands.Mode.VELOCITY);
            await(() -> wire.chat.stream().anyMatch(line -> line.text.contains("QQ 音乐")));
            String output = wire.chat.stream().filter(line -> line.player.equals(MusicServer.console().id())).map(Wire.Chat::text).toList().toString();
            assertTrue(output.contains("最近解析成功"));
            assertTrue(output.contains("暂无耗时数据"));
            assertTrue(output.contains("1 人收听"));
            assertTrue(output.contains("无未决交易"));
            assertFalse(output.contains("example.invalid"));
            assertFalse(output.contains(listener.id().toString()));
            assertFalse(wire.chat.stream().anyMatch(line -> line.player.equals(listener.id()) && line.text.contains("诊断")));
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void idlePlaylistOnlyRunsWithListenersAndCanBeDisabledLive() throws Exception {
        Path file = directory.resolve("config.properties");
        Files.writeString(file, "server-id=idle\nidle-playlist=netease:71,netease:72\nidle-delay-seconds=0\n");
        Wire wire = new Wire();
        var listener = peer("Listener");
        try (MusicServer server = track(new MusicServer(directory, ServerConfig.load(directory), provider(), wire))) {
            send(server, listener, "hello");
            await(() -> !wire.of(listener.id(), "snapshot").isEmpty());
            assertTrue(wire.last(listener.id(), "snapshot").get("current").isJsonNull());
            send(server, listener, "subscribe");
            await(() -> !wire.of(listener.id(), "audio").isEmpty());
            assertTrue(wire.last(listener.id(), "audio").get("automatic").getAsBoolean());
            assertEquals(71, wire.last(listener.id(), "audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsInt());
            server.command(MusicServer.console(), new String[]{"skip"});
            await(() -> wire.of(listener.id(), "audio").size() == 2);
            assertEquals(72, wire.last(listener.id(), "audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsInt());
            send(server, listener, "unsubscribe");
            await(() -> wire.last(listener.id(), "snapshot").get("historySize").getAsInt() == 2);
            assertTrue(wire.last(listener.id(), "snapshot").get("current").isJsonNull());
            send(server, listener, "subscribe");
            await(() -> wire.of(listener.id(), "audio").size() == 3);
            Files.writeString(file, "server-id=idle\nidle-playlist=\n");
            server.command(MusicServer.console(), new String[]{"reload"});
            await(() -> wire.last(listener.id(), "snapshot").get("historySize").getAsInt() == 3);
            assertTrue(wire.last(listener.id(), "snapshot").get("current").isJsonNull());
            assertTrue(wire.announcements.isEmpty());
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void slowAutoplayCannotReplaceAPlayerRequest() throws Exception {
        Files.writeString(directory.resolve("config.properties"), "idle-playlist=netease:71\nidle-delay-seconds=0\n");
        Wire wire = new Wire();
        var listener = peer("Listener");
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        MusicProvider slow = new MusicProvider() {
            @Override public Search search(String query, int page, int size) { return new Search(List.of(), false); }
            @Override public Audio resolve(long id) throws Exception {
                if (id == 71) {
                    started.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                }
                return provider().resolve(id);
            }
        };
        try (MusicServer server = track(new MusicServer(directory, ServerConfig.load(directory), slow, wire))) {
            send(server, listener, "hello");
            send(server, listener, "subscribe");
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var song = new JsonObject();
            song.addProperty("songId", 99);
            send(server, listener, "request", "priority", song);
            await(() -> !wire.of(listener.id(), "audio").isEmpty());
            release.countDown();
            await(() -> wire.of(listener.id(), "snapshot").stream().filter(m -> m.getAsJsonObject("body").get("ready").getAsBoolean()).count() >= 2);
            assertEquals(1, wire.of(listener.id(), "audio").size());
            assertEquals(99, wire.last(listener.id(), "snapshot").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsInt());
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        } finally { release.countDown(); }
    }
    @Test void successfulRequestsAnnounceOnceWithoutSubscribingObservers() throws Exception {
        Wire wire = new Wire();
        var requester = peer("Synthetic requester");
        var observer = peer("Synthetic observer");
        try (MusicServer server = server(wire)) {
            send(server, requester, "hello");
            send(server, requester, "subscribe");
            send(server, observer, "hello");
            JsonObject body = new JsonObject();
            body.addProperty("songId", 101);
            send(server, requester, "request", "first-request", body);
            await(() -> !wire.announcements.isEmpty());
            send(server, requester, "request", "first-request", body);
            send(server, requester, "request", "duplicate-song", body);
            await(() -> wire.of(requester.id(), "result").stream().anyMatch(m -> m.get("requestId").getAsString().equals("duplicate-song")));
            assertEquals(1, wire.announcements.size());
            String text = MusicChat.plain(wire.announcements.getFirst());
            assertTrue(text.contains(requester.name()));
            assertTrue(text.contains("Synthetic test song"));
            assertTrue(text.contains("Fixture channel"));
            assertTrue(text.contains("点击加入全服音乐"));
            assertFalse(wire.last(observer.id(), "snapshot").get("subscribed").getAsBoolean());
            assertTrue(wire.of(observer.id(), "audio").isEmpty());
            assertTrue(wire.errors.isEmpty());
        }
    }
    @Test void openMenuRequiresSupportAndDoesNotJoinTheChannel() throws Exception {
        Wire wire = new Wire();
        var player = peer("Listener");
        var other = peer("Other");
        try (MusicServer server = server(wire)) {
            server.command(player, new String[]{"open"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("尚未连接")));
            send(server, player, "hello");
            server.command(player, new String[]{"open"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("请更新")));
            JsonObject hello = new JsonObject();
            hello.addProperty("openMenu", true);
            send(server, player, "hello", "new-client", hello);
            send(server, other, "hello", "other-client", hello);
            server.command(player, new String[]{"open", "Other"});
            server.command(player, new String[]{"open"}, MusicCommands.Mode.VELOCITY);
            await(() -> !wire.of(player.id(), "openMenu").isEmpty());
            assertEquals(1, wire.of(player.id(), "openMenu").size());
            assertEquals(wire.last(player.id(), "welcome").get("epoch"), wire.last(player.id(), "openMenu").get("epoch"));
            assertTrue(wire.of(other.id(), "openMenu").isEmpty());
            assertTrue(wire.of(player.id(), "joinChannel").isEmpty());
            assertFalse(wire.last(player.id(), "snapshot").get("subscribed").getAsBoolean());
        }
    }
    @Test void chatJoinChecksClientSupportAndWaitsForTheClientToSubscribe() throws Exception {
        Wire wire = new Wire();
        var player = peer("Synthetic chat user");
        try (MusicServer server = server(wire)) {
            server.command(player, new String[]{"join"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("尚未连接")));
            send(server, player, "hello");
            server.command(player, new String[]{"join"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("更新至 1.6.9")));
            assertTrue(wire.of(player.id(), "joinChannel").isEmpty());
            JsonObject hello = new JsonObject();
            hello.addProperty("chatJoin", true);
            send(server, player, "hello", "capable-client", hello);
            server.command(player, new String[]{"join"});
            await(() -> !wire.of(player.id(), "joinChannel").isEmpty());
            assertEquals(wire.last(player.id(), "welcome").get("epoch"), wire.last(player.id(), "joinChannel").get("epoch"));
            assertEquals("test-network", wire.last(player.id(), "joinChannel").get("serverId").getAsString());
            send(server, player, "ping", "before-subscribe", new JsonObject());
            await(() -> wire.of(player.id(), "snapshot").stream().anyMatch(m -> m.get("requestId").getAsString().equals("before-subscribe")));
            assertFalse(wire.last(player.id(), "snapshot").get("subscribed").getAsBoolean());
            send(server, player, "subscribe");
            server.command(player, new String[]{"join"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("你已经加入")));
            assertEquals(1, wire.of(player.id(), "joinChannel").size());
            assertTrue(wire.last(player.id(), "snapshot").get("subscribed").getAsBoolean());
            assertTrue(wire.announcements.isEmpty());
            assertTrue(wire.errors.isEmpty());
        }
    }
    @Test void announcementFailureDoesNotRejectAnAcceptedSongOrStopTheQueue() throws Exception {
        Wire wire = new Wire();
        wire.failAnnouncements = true;
        var player = peer("Synthetic requester");
        MusicServer server = server(wire);
        try (server) {
            send(server, player, "hello");
            send(server, player, "subscribe");
            for (int i = 1; i <= 2; i++) {
                String rid = "delivery-failure-" + i;
                JsonObject body = new JsonObject();
                body.addProperty("songId", 100 + i);
                send(server, player, "request", rid, body);
                await(() -> wire.of(player.id(), "result").stream().anyMatch(m -> m.get("requestId").getAsString().equals(rid)));
                assertTrue(wire.last(player.id(), "result").get("ok").getAsBoolean());
            }
        }
        server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        QueueEngine restored = new QueueEngine(System::nanoTime, 3, 100, 0);
        restored.restore(JsonParser.parseString(Files.readString(directory.resolve("queue.json"))).getAsJsonObject());
        assertEquals(2, restored.queue().size() + (restored.current() == null ? 0 : 1));
        assertEquals(2, wire.errors.size());
        assertTrue(wire.errors.stream().allMatch(e -> e.getMessage().equals("Synthetic announcement delivery failure")));
    }
    @Test void rootHelpAndInvalidArgumentsProduceUsefulChatResponses() throws Exception {
        Wire wire = new Wire();
        var a = peer("Synthetic command user");
        try (MusicServer server = server(wire)) {
            server.command(a, new String[0]);
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("指令帮助")));
            server.command(a, new String[]{"queue", "not-a-page"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("参数必须是有效的数字")));
            server.command(a, new String[]{"help", "request"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("确认点歌费用")));
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void reloadPreservesPlaybackListenersAndQueuedEntriesWhenLimitsShrink() throws Exception {
        Wire wire = new Wire();
        var a = peer("Synthetic reload user");
        try (MusicServer server = server(wire)) {
            send(server, a, "hello");
            send(server, a, "subscribe");
            for (int i = 0; i < 4; i++) {
                String rid = "reload-song-" + i;
                JsonObject body = new JsonObject();
                body.addProperty("songId", 101 + i);
                send(server, a, "request", rid, body);
                await(() -> wire.of(a.id(), "result").stream().anyMatch(m -> m.get("requestId").getAsString().equals(rid)));
            }
            await(() -> !wire.of(a.id(), "audio").isEmpty());
            server.command(MusicServer.console(), new String[]{"pause"});
            await(() -> wire.last(a.id(), "snapshot").get("paused").getAsBoolean());
            JsonObject before = wire.last(a.id(), "snapshot");
            List<String> entries = server.suggest(a, new String[]{"withdraw", ""}, MusicCommands.Mode.FOLIA);
            assertEquals(3, entries.size());
            Files.writeString(directory.resolve("config.properties"), "server-id=test-network\nchannel-name=合成重载频道\nplayer-queue-limit=1\nqueue-limit=1\nrequest-cooldown-seconds=0\nsync-seconds=3\n");
            server.command(MusicServer.console(), new String[]{"reload"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.startsWith("配置重载成功")));
            JsonObject after = wire.last(a.id(), "snapshot");
            assertEquals(before.get("instance"), after.get("instance"));
            assertEquals(before.get("positionMs"), after.get("positionMs"));
            assertTrue(after.get("paused").getAsBoolean());
            assertEquals(1, after.get("listeners").getAsInt());
            assertEquals(3, after.get("queueSize").getAsInt());
            assertEquals(entries, server.suggest(a, new String[]{"withdraw", ""}, MusicCommands.Mode.FOLIA));
            assertEquals("合成重载频道", wire.last(a.id(), "welcome").get("channelName").getAsString());
            server.close();
            server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
            QueueEngine restored = new QueueEngine(System::nanoTime, 1, 1, 0);
            restored.restore(JsonParser.parseString(Files.readString(directory.resolve("queue.json"))).getAsJsonObject());
            assertEquals(3, restored.queue().size());
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void invalidReloadKeepsTheRunningConfigurationAndCorrectedReloadSucceeds() throws Exception {
        Wire wire = new Wire();
        var a = peer("Synthetic config user");
        try (MusicServer server = server(wire)) {
            send(server, a, "hello");
            await(() -> !wire.of(a.id(), "welcome").isEmpty());
            Files.writeString(directory.resolve("config.properties"), "server-id=test-network\nchannel-name=Invalid update\nqueue-limit=0\n");
            server.command(MusicServer.console(), new String[]{"reload"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.startsWith("配置重载失败")));
            send(server, a, "hello", "after-invalid-reload", new JsonObject());
            await(() -> wire.of(a.id(), "welcome").stream().anyMatch(m -> m.get("requestId").getAsString().equals("after-invalid-reload")));
            assertEquals("Fixture channel", wire.last(a.id(), "welcome").get("channelName").getAsString());
            Files.writeString(directory.resolve("config.properties"), "server-id=test-network\nchannel-name=Corrected update\nqueue-limit=10\n");
            server.command(MusicServer.console(), new String[]{"reload"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.startsWith("配置重载成功")));
            assertEquals("Corrected update", wire.last(a.id(), "welcome").get("channelName").getAsString());
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void languageReloadAppliesWithConfigAndInvalidLanguageKeepsBothRunningSnapshots() throws Exception {
        Wire wire = new Wire();
        var a = peer("Synthetic theme user");
        try (MusicServer server = server(wire)) {
            send(server, a, "hello");
            await(() -> !wire.of(a.id(), "welcome").isEmpty());
            Files.writeString(directory.resolve("config.properties"), "server-id=test-network\nchannel-name=First channel\n");
            Files.writeString(directory.resolve("messages.properties"), "help.title=自定义合成帮助\ncolor.action=#67E8F9\nreload.success=<success>合成语言应用成功</success>\n");
            server.command(MusicServer.console(), new String[]{"reload"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.equals("合成语言应用成功")));
            server.command(a, new String[]{"help"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("自定义合成帮助")));
            MusicMessages first = server.messages();
            assertEquals("First channel", wire.last(a.id(), "welcome").get("channelName").getAsString());
            Files.writeString(directory.resolve("messages.properties"), "color.action=incorrect-color\n");
            Files.writeString(directory.resolve("config.properties"), "server-id=test-network\nchannel-name=Should not apply\n");
            server.command(MusicServer.console(), new String[]{"reload"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("color.action") && c.text.startsWith("配置重载失败")));
            assertSame(first, server.messages());
            send(server, a, "hello", "after-bad-language", new JsonObject());
            await(() -> wire.of(a.id(), "welcome").stream().anyMatch(m -> m.get("requestId").getAsString().equals("after-bad-language")));
            assertEquals("First channel", wire.last(a.id(), "welcome").get("channelName").getAsString());
            Files.writeString(directory.resolve("messages.properties"), "help.title=Second theme\n");
            Files.writeString(directory.resolve("config.properties"), "server-id=test-network\nqueue-limit=0\n");
            server.command(MusicServer.console(), new String[]{"reload"});
            await(() -> wire.chat.stream().anyMatch(c -> c.text.contains("queue-limit") && c.text.startsWith("配置重载失败")));
            assertSame(first, server.messages());
            Files.writeString(directory.resolve("config.properties"), "server-id=test-network\nchannel-name=Corrected channel\n");
            server.command(MusicServer.console(), new String[]{"reload"});
            await(() -> server.messages().text("help.title").equals("Second theme"));
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void optInSharedPlaybackRehandshakeAndVoteWorkEndToEnd() throws Exception {
        Wire wire = new Wire();
        var a = peer("A");
        var b = peer("B");
        try (MusicServer server = server(wire)) {
            send(server, a, "hello");
            send(server, b, "hello");
            send(server, a, "subscribe");
            JsonObject request = new JsonObject();
            request.addProperty("songId", 101);
            send(server, a, "request", "same-request", request);
            await(() -> !wire.of(a.id(), "audio").isEmpty());
            assertTrue(wire.of(b.id(), "audio").isEmpty());
            String instance = wire.last(a.id(), "audio").get("instance").getAsString();
            send(server, b, "subscribe");
            await(() -> !wire.of(b.id(), "audio").isEmpty());
            assertEquals(instance, wire.last(b.id(), "audio").get("instance").getAsString());
            send(server, b, "hello");
            send(server, b, "subscribe");
            send(server, a, "request", "same-request", request);
            send(server, a, "queue");
            await(() -> !wire.of(a.id(), "queuePage").isEmpty());
            assertEquals(0, wire.last(a.id(), "queuePage").get("total").getAsInt());
            assertEquals(2, wire.last(b.id(), "snapshot").get("listeners").getAsInt());
            assertEquals(1, wire.last(b.id(), "snapshot").get("votesRequired").getAsInt());
            send(server, a, "vote");
            await(() -> wire.last(a.id(), "snapshot").get("current").isJsonNull());
            assertEquals(2, wire.chat.stream().filter(c -> c.text().contains("\u5207\u6b4c\u6295\u7968\u5df2\u901a\u8fc7")).count());
            assertTrue(wire.errors.isEmpty());
        }
    }
    @Test void prefetchRetriesTwiceWithBackoffAndResetsForTheNextEntry() {
        var retry = new MusicServer.PrefetchRetry();
        long second = TimeUnit.SECONDS.toNanos(1);
        assertTrue(retry.ready("one", 0));
        retry.failed(0);
        assertFalse(retry.ready("one", 3 * second - 1));
        assertTrue(retry.ready("one", 3 * second));
        retry.failed(3 * second);
        assertFalse(retry.ready("one", 9 * second - 1));
        assertTrue(retry.ready("one", 9 * second));
        retry.failed(9 * second);
        assertFalse(retry.ready("one", 60 * second));
        assertTrue(retry.ready("two", 60 * second));
    }
    @Test void saturatedSearchPoolStillAllowsPlaybackAndRejectsExcessSearches() throws Exception {
        var wire = new Wire();
        var player = peer("Listener");
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var slow = new MusicProvider() {
            @Override public Search search(String query, int page, int size) throws Exception {
                started.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) throw new TimeoutException();
                return new Search(List.of(), false);
            }
            @Override public Audio resolve(long id) throws Exception { return provider().resolve(id); }
        };
        try (var server = track(new MusicServer(directory, new ServerConfig("test", "Fixture", 3, 100, 0, 10), slow, wire))) {
            var query = new JsonObject();
            query.addProperty("query", "slow");
            for (int i = 0; i < 17; i++) {
                var searcher = peer("Searcher " + i);
                send(server, searcher, "hello");
                for (int j = 0; j < 4; j++) send(server, searcher, "search", "search-" + j, query);
            }
            assertTrue(started.await(5, TimeUnit.SECONDS));
            send(server, player, "hello");
            send(server, player, "subscribe");
            send(server, player, "search", "overflow", query);
            var song = new JsonObject();
            song.addProperty("songId", 101);
            send(server, player, "request", "play", song);
            await(() -> !wire.of(player.id(), "audio").isEmpty());
            assertTrue(wire.of(player.id(), "result").stream().anyMatch(m -> m.get("requestId").getAsString().equals("overflow")
                    && !m.getAsJsonObject("body").get("ok").getAsBoolean()));
            assertTrue(wire.errors.isEmpty());
        } finally { release.countDown(); }
    }
    @Test void nextTrackIsResolvedAndSentBeforeTheCurrentSongEnds() throws Exception {
        Wire wire = new Wire();
        var listener = peer("Prefetch listener");
        var observer = peer("Prefetch observer");
        Map<Long, java.util.concurrent.atomic.AtomicInteger> resolutions = new ConcurrentHashMap<>();
        MusicProvider nearEnd = new MusicProvider() {
            @Override public Search search(String query, int page, int pageSize) { return new Search(List.of(), false); }
            @Override public Audio resolve(long id) {
                resolutions.computeIfAbsent(id, ignored -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
                return new Audio(new Track(id, "Synthetic prefetch song " + id, List.of("Fixture"), 31_000, ""),
                        "https://example.invalid/" + id + ".mp3", "", "");
            }
        };
        try (MusicServer server = track(new MusicServer(directory, new ServerConfig("prefetch-test", "Fixture channel", 3, 100, 0, 1), nearEnd, wire))) {
            send(server, listener, "hello");
            send(server, listener, "subscribe");
            send(server, observer, "hello");
            for (long id : List.of(101L, 102L)) {
                JsonObject body = new JsonObject();
                body.addProperty("songId", id);
                String request = "prefetch-request-" + id;
                send(server, listener, "request", request, body);
                await(() -> wire.of(listener.id(), "result").stream().anyMatch(m -> m.get("requestId").getAsString().equals(request)));
            }
            await(() -> !wire.of(listener.id(), "prefetchAudio").isEmpty());
            JsonObject prefetched = wire.last(listener.id(), "prefetchAudio");
            assertEquals(102, prefetched.getAsJsonObject("track").get("id").getAsLong());
            assertEquals("https://example.invalid/102.mp3", prefetched.get("url").getAsString());
            assertTrue(wire.of(observer.id(), "prefetchAudio").isEmpty());
            assertEquals(2, resolutions.get(102L).get());
            server.command(MusicServer.console(), new String[]{"skip"});
            await(() -> wire.of(listener.id(), "audio").stream().anyMatch(m ->
                    m.getAsJsonObject("body").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsLong() == 102));
            assertEquals(2, resolutions.get(102L).get());
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void chatVotesReachOnlySubscribersAndOldPromptsCannotSkipTheNextSong() throws Exception {
        Wire wire = new Wire();
        var listeners = new ArrayList<MusicServer.Peer>();
        for (int i = 0; i < 7; i++) listeners.add(peer("Fixture listener " + i));
        var observer = peer("Not subscribed");
        var a = listeners.getFirst();
        var b = listeners.get(1);
        try (MusicServer server = server(wire)) {
            send(server, observer, "hello");
            for (var listener : listeners) {
                send(server, listener, "hello");
                send(server, listener, "subscribe");
            }
            JsonObject request = new JsonObject();
            request.addProperty("songId", 101);
            send(server, a, "request", "first", request);
            await(() -> !wire.of(a.id(), "audio").isEmpty());
            String instance = wire.last(a.id(), "audio").get("instance").getAsString();
            request = new JsonObject();
            request.addProperty("songId", 102);
            send(server, a, "request", "second", request);
            await(() -> wire.of(a.id(), "result").stream().anyMatch(m -> m.get("requestId").getAsString().equals("second")));
            JsonObject vote = new JsonObject();
            vote.addProperty("instance", instance);
            send(server, a, "vote", "first-vote", vote);
            await(() -> wire.prompts.size() == 7);
            assertTrue(wire.prompts.stream().noneMatch(p -> p.player().equals(observer.id())));
            assertTrue(wire.prompts.stream().allMatch(p -> p.command().equals("/minekumusic vote " + instance) && p.text().contains("1/2")));
            assertTrue(wire.prompts.stream().allMatch(p -> p.text().contains("发起者：" + a.name())
                    && p.text().contains("已投票：" + a.name())));
            String[] click = wire.prompts.getFirst().command().substring("/minekumusic ".length()).split(" ");
            server.command(a, click);
            await(() -> wire.chat.stream().anyMatch(c -> c.player().equals(a.id()) && c.text().equals("你已经为这首歌投过票了")));
            assertEquals(7, wire.prompts.size());
            assertEquals(1, wire.last(a.id(), "snapshot").get("votes").getAsInt());
            server.command(b, click);
            await(() -> wire.of(a.id(), "audio").size() == 2);
            String next = wire.last(a.id(), "audio").get("instance").getAsString();
            assertNotEquals(instance, next);
            assertEquals(102, wire.last(a.id(), "audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsLong());
            assertEquals(7, wire.chat.stream().filter(c -> c.text().contains("\u5207\u6b4c\u6295\u7968\u5df2\u901a\u8fc7")).count());
            assertTrue(wire.chat.stream().filter(c -> c.text().contains("切歌投票已通过")).allMatch(c ->
                    c.text().contains("发起者：" + a.name()) && c.text().contains("已投票：" + a.name() + "、" + b.name())));
            assertTrue(wire.chat.stream().noneMatch(c -> c.player().equals(observer.id())));
            server.command(listeners.get(2), click);
            await(() -> wire.chat.stream().anyMatch(c -> c.text().equals("歌曲已切换，这条切歌投票已失效")));
            send(server, a, "vote", "old-ui-vote", vote);
            await(() -> wire.of(a.id(), "result").stream().anyMatch(m -> m.get("requestId").getAsString().equals("old-ui-vote")));
            assertFalse(wire.last(a.id(), "result").get("ok").getAsBoolean());
            send(server, a, "ping");
            await(() -> wire.last(a.id(), "snapshot").get("instance").getAsString().equals(next));
            assertEquals(0, wire.last(a.id(), "snapshot").get("votes").getAsInt());
            assertEquals(7, wire.prompts.size());
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
            var nextVoter = listeners.get(2);
            send(server, nextVoter, "vote");
            await(() -> wire.prompts.size() == 14);
            assertTrue(wire.prompts.subList(7, 14).stream().allMatch(p -> p.text().contains("发起者：" + nextVoter.name())
                    && p.text().contains("已投票：" + nextVoter.name()) && !p.text().contains(a.name()) && !p.text().contains(b.name())));
        }
    }
    @Test void votePromptsShowEveryVoterAndNewSubscribersReceiveTheNames() throws Exception {
        Wire wire = new Wire();
        var listeners = new ArrayList<MusicServer.Peer>();
        for (int i = 0; i < 14; i++) listeners.add(peer("Voter " + i));
        var a = listeners.get(0);
        var b = listeners.get(1);
        var late = peer("Late listener");
        try (MusicServer server = server(wire)) {
            for (var listener : listeners) {
                send(server, listener, "hello");
                send(server, listener, "subscribe");
            }
            JsonObject request = new JsonObject();
            request.addProperty("songId", 101);
            send(server, a, "request", "request", request);
            await(() -> !wire.of(a.id(), "audio").isEmpty());
            send(server, a, "vote");
            await(() -> wire.prompts.size() == 14);
            server.command(b, new String[]{"vote"});
            await(() -> wire.prompts.size() == 28);
            assertTrue(wire.prompts.subList(14, 28).stream().allMatch(p -> p.text().contains("2/3")
                    && p.text().contains("发起者：" + a.name()) && p.text().contains("已投票：" + a.name() + "、" + b.name())));
            send(server, late, "hello");
            send(server, late, "subscribe");
            await(() -> wire.prompts.size() == 29);
            var prompt = wire.prompts.getLast();
            assertEquals(late.id(), prompt.player());
            assertTrue(prompt.text().contains("发起者：" + a.name()));
            assertTrue(prompt.text().contains("已投票：" + a.name() + "、" + b.name()));
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void oneVoteThatImmediatelySkipsStillShowsTheInitiatorAndVoter() throws Exception {
        Wire wire = new Wire();
        var a = peer("Solo voter");
        try (MusicServer server = server(wire)) {
            send(server, a, "hello");
            send(server, a, "subscribe");
            JsonObject request = new JsonObject();
            request.addProperty("songId", 101);
            send(server, a, "request", "request", request);
            await(() -> !wire.of(a.id(), "audio").isEmpty());
            send(server, a, "vote");
            await(() -> wire.chat.stream().anyMatch(c -> c.text().contains("切歌投票已通过")));
            assertTrue(wire.chat.stream().filter(c -> c.text().contains("切歌投票已通过")).allMatch(c ->
                    c.text().contains("发起者：Solo voter") && c.text().contains("已投票：Solo voter")));
            assertTrue(wire.prompts.isEmpty());
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void forcedSkipsIdentifyTheAdministratorOrConsoleToChannelListeners() throws Exception {
        Wire wire = new Wire();
        var a = peer("Listening player");
        var admin = new MusicServer.Peer(UUID.randomUUID(), "Named administrator", true, true, true, true);
        try (MusicServer server = server(wire)) {
            send(server, a, "hello");
            send(server, a, "subscribe");
            for (var actor : List.of(admin, MusicServer.console())) {
                JsonObject request = new JsonObject();
                request.addProperty("songId", 101);
                int audioCount = wire.of(a.id(), "audio").size();
                send(server, a, "request", UUID.randomUUID().toString(), request);
                await(() -> wire.of(a.id(), "audio").size() > audioCount);
                server.command(actor, new String[]{"skip"});
                await(() -> wire.chat.stream().anyMatch(c -> c.player().equals(a.id()) && c.text().contains("操作人：" + actor.name())));
            }
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void unsubscribeCanPassVoteAndAnnouncesOnlyToRemainingListeners() throws Exception { leavingCanPassVote(false); }
    @Test void disconnectCanPassVoteAndAnnouncesOnlyToRemainingListeners() throws Exception { leavingCanPassVote(true); }
    private void leavingCanPassVote(boolean disconnect) throws Exception {
        Wire wire = new Wire();
        var listeners = new ArrayList<MusicServer.Peer>();
        for (int i = 0; i < 7; i++) listeners.add(peer("Fixture listener " + i));
        var a = listeners.getFirst();
        var leaving = listeners.getLast();
        try (MusicServer server = server(wire)) {
            for (var listener : listeners) {
                send(server, listener, "hello");
                send(server, listener, "subscribe");
            }
            JsonObject request = new JsonObject();
            request.addProperty("songId", 101);
            send(server, a, "request", "request", request);
            await(() -> !wire.of(a.id(), "audio").isEmpty());
            send(server, a, "vote");
            await(() -> wire.last(a.id(), "snapshot").get("votes").getAsInt() == 1);
            if (disconnect) server.disconnect(leaving.id());
            else send(server, leaving, "unsubscribe");
            await(() -> wire.last(a.id(), "snapshot").get("current").isJsonNull());
            var announcements = wire.chat.stream().filter(c -> c.text().contains("\u5207\u6b4c\u6295\u7968\u5df2\u901a\u8fc7")).toList();
            assertEquals(6, announcements.size());
            assertTrue(announcements.stream().allMatch(c -> c.text().contains("发起者：" + a.name())
                    && c.text().contains("已投票：" + a.name()) && !c.text().contains(leaving.name())));
            assertTrue(announcements.stream().noneMatch(c -> c.player().equals(leaving.id())));
            assertEquals(6, wire.last(a.id(), "snapshot").get("listeners").getAsInt());
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        }
    }
    @Test void idleQueueIsNotRewrittenByListenersOrCheckpoints() throws Exception {
        Wire wire = new Wire();
        var a = peer("A");
        MusicServer server = server(wire);
        Path file = directory.resolve("queue.json");
        var marker = java.nio.file.attribute.FileTime.fromMillis(1_000_000L);
        try (server) {
            send(server, a, "hello");
            send(server, a, "subscribe");
            await(() -> Files.isRegularFile(file));
            Files.setLastModifiedTime(file, marker);
            send(server, a, "unsubscribe");
            int snapshots = wire.of(a.id(), "snapshot").size();
            // Six periodic snapshots span at least one five-second checkpoint.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (wire.of(a.id(), "snapshot").size() < snapshots + 7 && System.nanoTime() < deadline) Thread.sleep(30);
            assertTrue(wire.of(a.id(), "snapshot").size() >= snapshots + 7);
        }
        server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(marker, Files.getLastModifiedTime(file));
    }
    @Test void disconnectsWithoutSubscriptionsDoNotBroadcastAndCompactPingsKeepAccounts() throws Exception {
        var wire = new Wire();
        var listener = peer("Listener");
        var observer = peer("Observer");
        try (var server = track(new MusicServer(directory, new ServerConfig("test", "Fixture", 3, 100, 0, 10), provider(), wire))) {
            JsonObject hello = new JsonObject();
            hello.addProperty("accountSharing", true);
            hello.addProperty("compactSnapshots", true);
            send(server, listener, "hello", "start", hello);
            send(server, observer, "hello");
            await(() -> wire.of(listener.id(), "snapshot").stream().anyMatch(m -> {
                var rows = m.getAsJsonObject("body").getAsJsonArray("accounts");
                return rows != null && rows.size() == 2 && rows.asList().stream()
                        .noneMatch(row -> row.getAsJsonObject().get("state").getAsString().equals("checking"));
            }));
            int before = wire.of(listener.id(), "snapshot").size();
            for (int i = 0; i < 20; i++) server.disconnect(UUID.randomUUID());
            server.disconnect(observer.id());
            send(server, listener, "ping", "barrier", new JsonObject());
            await(() -> wire.of(listener.id(), "snapshot").stream().anyMatch(m -> m.get("requestId").getAsString().equals("barrier")));
            assertEquals(before + 1, wire.of(listener.id(), "snapshot").size());
            assertFalse(wire.last(listener.id(), "snapshot").has("accounts"));
        }
    }
    @Test void legacyClientsStillReceiveFullAccountsOnEveryPing() throws Exception {
        var wire = new Wire();
        var player = peer("Legacy");
        try (var server = server(wire)) {
            JsonObject hello = new JsonObject();
            hello.addProperty("accountSharing", true);
            send(server, player, "hello", "start", hello);
            send(server, player, "ping", "first", new JsonObject());
            send(server, player, "ping", "second", new JsonObject());
            await(() -> wire.of(player.id(), "snapshot").stream().anyMatch(m -> m.get("requestId").getAsString().equals("second")));
            assertTrue(wire.of(player.id(), "snapshot").stream().allMatch(m -> m.getAsJsonObject("body").has("accounts")));
        }
    }
    @Test void backupsKeepThreeStructuralVersionsAndSkipFrequentProgressWrites() throws Exception {
        var wire = new Wire();
        var store = new QueueStore(directory, wire);
        for (int i = 1; i <= 4; i++) store.write("{\"queue\":[],\"positionMs\":" + i + "}", true);
        store.write("{\"queue\":[],\"positionMs\":5}", false);
        for (int i = 1; i <= 3; i++) {
            String saved = Files.readString(directory.resolve("queue.json.bak." + i));
            assertEquals(5 - i, JsonParser.parseString(saved).getAsJsonObject().get("positionMs").getAsInt());
        }
        assertFalse(Files.exists(directory.resolve("queue.json.bak.4")));
        Files.createDirectory(directory.resolve("queue.json.bak.next.tmp"));
        store.write("{\"queue\":[]}", true);
        assertEquals("{\"queue\":[]}", Files.readString(directory.resolve("queue.json")));
        assertEquals(1, wire.errors.size());
    }
    @Test void brokenQueuePreservesOriginalAndRecoversTheNewestValidBackupWithoutCharging() throws Exception {
        var wire = new Wire();
        var player = peer("Player");
        Path file = directory.resolve("queue.json");
        String damaged = "{\"queue\":[],\"pendingPurchase\":{\"payment\":";
        Files.writeString(file, damaged);
        Files.writeString(directory.resolve("queue.json.bak.1"), "{\"queue\":[{}]}");
        var saved = new QueueEngine(System::nanoTime, 3, 100, 0);
        saved.subscribe("a");
        saved.add("a", "A", provider().resolve(101).track());
        var backup = saved.save();
        var payment = new EconomyService.Payment(UUID.randomUUID().toString(), player.id(), player.name(),
                java.math.BigDecimal.TEN, "local", System.currentTimeMillis());
        var pending = new MusicServer.Purchase(payment, provider().resolve(102).track(), "old-payment", "KU");
        backup.add("pendingPurchase", MusicProtocol.GSON.toJsonTree(pending));
        Files.writeString(directory.resolve("queue.json.bak.2"), backup.toString());
        Files.writeString(directory.resolve("queue.recovery.json"), "broken recovery");
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var config = new ServerConfig("test", "Fixture", 3, 100, 0, 10, true, java.math.BigDecimal.TEN, "KU", false, "");
        try (var server = track(new MusicServer(directory, config, provider(), wire, ignored -> {
            attempts.incrementAndGet();
            return CompletableFuture.completedFuture(EconomyService.Result.paid());
        }))) {
            send(server, player, "hello");
            send(server, player, "subscribe");
            await(() -> !wire.of(player.id(), "audio").isEmpty());
            assertEquals(101, wire.last(player.id(), "audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsLong());
            JsonObject song = new JsonObject();
            song.addProperty("songId", 102);
            send(server, player, "quoteRequest", "check", song);
            await(() -> wire.of(player.id(), "result").stream().anyMatch(m -> m.get("requestId").getAsString().equals("check")));
            assertTrue(wire.of(player.id(), "requestQuote").isEmpty());
            assertTrue(wire.last(player.id(), "result").get("message").getAsString().contains("recovery"));
            assertFalse(wire.errors.isEmpty());
            server.close();
            server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        assertEquals(damaged, Files.readString(file));
        assertEquals(0, attempts.get());
        var recovered = JsonParser.parseString(Files.readString(directory.resolve("queue.recovery.json"))).getAsJsonObject();
        assertTrue(recovered.get("pendingPurchase").isJsonNull());
        try (var files = Files.newDirectoryStream(directory, "queue.recovery.json.corrupt-*")) {
            assertEquals("broken recovery", Files.readString(files.iterator().next()));
        }
    }
    @Test void noValidBackupNeverOverwritesBrokenQueueEvenOnShutdown() throws Exception {
        var file = directory.resolve("queue.json");
        String original = "{\"queue\":[],\"pendingPurchase\":{}}";
        Files.writeString(file, original);
        Wire wire = new Wire();
        var server = server(wire);
        server.close();
        server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(original, Files.readString(file));
        assertFalse(wire.errors.isEmpty());
    }
    @Test void searchIsPagedAndShutdownPersistsCurrentSong() throws Exception {
        Wire wire = new Wire();
        var a = peer("A");
        MusicServer initial = server(wire);
        try (MusicServer server = initial) {
            send(server, a, "hello");
            send(server, a, "subscribe");
            JsonObject search = new JsonObject();
            search.addProperty("query", "fixture");
            search.addProperty("page", 1);
            send(server, a, "search", "search-page", search);
            await(() -> !wire.of(a.id(), "searchResults").isEmpty());
            assertEquals(1, wire.last(a.id(), "searchResults").get("page").getAsInt());
            JsonObject request = new JsonObject();
            request.addProperty("songId", 101);
            send(server, a, "request", "request", request);
            await(() -> !wire.of(a.id(), "audio").isEmpty());
        }
        initial.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        await(() -> {
            try { return Files.exists(directory.resolve("queue.json")) && !JsonParser.parseString(Files.readString(directory.resolve("queue.json"))).getAsJsonObject().get("current").isJsonNull(); }
            catch (Exception e) { return false; }
        });
        Wire restarted = new Wire();
        MusicServer second = server(restarted);
        try (MusicServer server = second) {
            send(server, a, "hello");
            send(server, a, "subscribe");
            await(() -> !restarted.of(a.id(), "audio").isEmpty());
            assertEquals(101, restarted.last(a.id(), "audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsLong());
            assertTrue(restarted.announcements.isEmpty());
        }
        second.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        assertTrue(restarted.errors.isEmpty(), restarted.errors.toString());
    }
    @Test void resolvingRequestFromDisconnectedSessionCannotEnterNewSession() throws Exception {
        Wire wire = new Wire();
        var a = peer("A");
        CountDownLatch resolving = new CountDownLatch(1), release = new CountDownLatch(1);
        MusicProvider delayed = new MusicProvider() {
            @Override public Search search(String query, int page, int pageSize) { return new Search(List.of(), false); }
            @Override public Audio resolve(long id) throws Exception {
                if (id == 101) {
                    resolving.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                }
                return new Audio(new Track(id, "Synthetic delayed song", List.of("Fixture"), 180000, ""),
                        "https://example.invalid/synthetic-test.mp3", "", "");
            }
        };
        try (MusicServer server = track(new MusicServer(directory, new ServerConfig("test", "Test", 3, 100, 0, 1), delayed, wire))) {
            send(server, a, "hello");
            send(server, a, "subscribe");
            JsonObject old = new JsonObject();
            old.addProperty("songId", 101);
            send(server, a, "request", "old-session-request", old);
            assertTrue(resolving.await(5, TimeUnit.SECONDS));
            server.disconnect(a.id());
            send(server, a, "hello");
            send(server, a, "subscribe");
            JsonObject fresh = new JsonObject();
            fresh.addProperty("songId", 102);
            send(server, a, "request", "new-session-request", fresh);
            release.countDown();
            await(() -> !wire.of(a.id(), "audio").isEmpty());
            assertEquals(102, wire.last(a.id(), "audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsLong());
            assertTrue(wire.of(a.id(), "result").stream().noneMatch(m -> m.get("requestId").getAsString().equals("old-session-request")));
            assertTrue(wire.errors.isEmpty(), wire.errors.toString());
        } finally { release.countDown(); }
    }
}
