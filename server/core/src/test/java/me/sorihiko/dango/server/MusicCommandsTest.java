package me.sorihiko.dango.server;

import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.stream.IntStream;
import static me.sorihiko.dango.server.MusicCommands.*;
import static org.junit.jupiter.api.Assertions.*;

class MusicCommandsTest {
    private final MusicServer.Peer listener = new MusicServer.Peer(UUID.randomUUID(), "Synthetic listener", true, true, true, false);
    private final MusicServer.Peer admin = MusicServer.console();

    @Test void historyPagesAndDiagnosticsRespectPermissionsAndDeploymentMode() {
        Snapshot state = new Snapshot(List.of(), "", 21);
        for (Mode mode : List.of(Mode.FOLIA, Mode.VELOCITY)) {
            assertEquals(List.of("1", "2", "3"), suggest(listener, mode, new String[]{"history", ""}, state));
            assertFalse(allowed(listener, "diagnose", mode));
            assertTrue(allowed(admin, "diagnose", mode));
            assertTrue(suggest(listener, mode, new String[]{"help", "diag"}, state).isEmpty());
        }
        assertFalse(allowed(admin, "diagnose", Mode.BRIDGE)); assertFalse(allowed(admin, "history", Mode.BRIDGE));
    }

    @Test void openMenuIsAPlayerOnlyCommandOnTheChannelHost() {
        var denied = new MusicServer.Peer(UUID.randomUUID(), "Denied", false, false, false, false);
        for (Mode mode : List.of(Mode.FOLIA, Mode.VELOCITY)) {
            assertEquals(List.of("open"), suggest(listener, mode, new String[]{"op"}, Snapshot.EMPTY));
            assertFalse(allowed(admin, "open", mode));
            assertFalse(allowed(denied, "open", mode));
            assertTrue(help(listener, mode, "open").stream().map(MusicChat::plain).anyMatch(line -> line.contains("打开音乐主菜单")));
        }
        assertFalse(allowed(listener, "open", Mode.BRIDGE));
    }

    @Test void fabricModeIsAChannelHostWithoutEconomyReconciliation() {
        assertTrue(known("reload", Mode.FABRIC)); assertTrue(known("login", Mode.FABRIC)); assertTrue(known("diagnose", Mode.FABRIC));
        assertFalse(known("payment", Mode.FABRIC)); assertFalse(allowed(admin, "payment", Mode.FABRIC));
        assertTrue(allowed(admin, "reload", Mode.FABRIC)); assertTrue(allowed(listener, "queue", Mode.FABRIC));
        assertFalse(allowed(listener, "reload", Mode.FABRIC));
        assertTrue(suggest(admin, Mode.FABRIC, new String[]{"pay"}, Snapshot.EMPTY).isEmpty());
    }

    @Test void completionUsesPermissionsPrefixesAndArgumentPosition() {
        assertEquals(List.of("join"), suggest(listener, Mode.FOLIA, new String[]{"jo"}, Snapshot.EMPTY));
        assertEquals(List.of("join"), suggest(listener, Mode.VELOCITY, new String[]{"help", "jo"}, Snapshot.EMPTY));
        assertEquals(List.of("request"), suggest(listener, Mode.FOLIA, new String[]{"RE"}, Snapshot.EMPTY));
        assertEquals(List.of("request", "resume", "remove", "reload"), suggest(
                new MusicServer.Peer(UUID.randomUUID(), "Synthetic admin", true, true, true, true), Mode.FOLIA, new String[]{"re"}, Snapshot.EMPTY));
        assertEquals(List.of("reload"), suggest(admin, Mode.VELOCITY, new String[]{"help", "rel"}, Snapshot.EMPTY));
        assertEquals(List.of("netease", "qq", "kugou"), suggest(listener, Mode.FOLIA, new String[]{"search", ""}, Snapshot.EMPTY));
        assertEquals(List.of("kugou"), suggest(listener, Mode.FOLIA, new String[]{"request", "ku"}, Snapshot.EMPTY));
        assertEquals(List.of("netease", "qq", "kugou", "status", "cancel"), suggest(admin, Mode.FOLIA, new String[]{"login", ""}, Snapshot.EMPTY));
        assertTrue(suggest(listener, Mode.FOLIA, new String[]{"queue", "1", ""}, Snapshot.EMPTY).isEmpty());
        assertEquals(List.of("clearhistory"), suggest(admin, Mode.FOLIA, new String[]{"clearh"}, Snapshot.EMPTY));
        assertFalse(allowed(listener, "clearhistory", Mode.FOLIA));
        assertTrue(allowed(admin, "clearhistory", Mode.FOLIA));
        assertFalse(known("clearhistory", Mode.BRIDGE));
    }
    @Test void queueSuggestionsUseOwnEntriesAndActualPageCount() {
        List<QueueItem> items = IntStream.range(0, 41).mapToObj(i -> new QueueItem("synthetic-entry-" + i,
                i < 2 ? listener.id().toString() : "another-synthetic-listener")).toList();
        Snapshot state = new Snapshot(items, "synthetic-playing-instance");
        assertEquals(List.of("1", "2", "3"), suggest(listener, Mode.FOLIA, new String[]{"queue", ""}, state));
        assertEquals(List.of("synthetic-entry-0", "synthetic-entry-1"), suggest(listener, Mode.FOLIA, new String[]{"withdraw", ""}, state));
        assertEquals(List.of("synthetic-entry-40"), suggest(admin, Mode.FOLIA, new String[]{"remove", "synthetic-entry-40"}, state));
        assertEquals(List.of("synthetic-playing-instance"), suggest(listener, Mode.FOLIA, new String[]{"vote", ""}, state));
    }
    @Test void bridgeAndProxyExposeTheirRespectiveCommands() {
        assertFalse(allowed(admin, "join", Mode.FOLIA));
        assertFalse(allowed(listener, "join", Mode.BRIDGE));
        assertFalse(allowed(new MusicServer.Peer(UUID.randomUUID(), "Synthetic denied listener", false, false, false, false), "join", Mode.VELOCITY));
        assertTrue(allowed(new MusicServer.Peer(UUID.randomUUID(), "Synthetic listen-only user", true, false, false, false), "join", Mode.VELOCITY));
        assertEquals(List.of("help", "reload", "payment"), suggest(admin, Mode.BRIDGE, new String[]{""}, Snapshot.EMPTY));
        assertEquals(List.of("paid"), suggest(admin, Mode.BRIDGE, new String[]{"payment", "synthetic-id", "p"}, Snapshot.EMPTY));
        assertFalse(suggest(admin, Mode.VELOCITY, new String[]{""}, Snapshot.EMPTY).contains("payment"));
        assertTrue(help(admin, Mode.BRIDGE, "").stream().map(MusicChat::plain).anyMatch(line -> line.contains("经济桥接")));
    }
    @Test void helpExplainsReloadAndFiltersCommandsForTheCaller() {
        List<String> help = help(listener, Mode.FOLIA, "").stream().map(MusicChat::plain).toList();
        assertTrue(help.stream().anyMatch(line -> line.startsWith("/minekumusic request") && line.contains("确认")));
        assertFalse(help.stream().anyMatch(line -> line.startsWith("/minekumusic reload")));
        assertTrue(help(admin, Mode.FOLIA, "RELOAD").stream().map(MusicChat::plain).anyMatch(line -> line.contains("变更需重启")));
        assertEquals("help", name(new String[0]));
    }
}
