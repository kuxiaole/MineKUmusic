package me.sorihiko.dango.server;

import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.protocol.MusicProtocol.SongRef;
import me.sorihiko.dango.protocol.MusicProtocol.Track;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class KugouProviderTest {
    @TempDir Path directory;
    private static KugouProvider.Response json(String body) {
        return new KugouProvider.Response(200, body.getBytes(StandardCharsets.UTF_8));
    }
    private KugouProvider provider(KugouProvider.Transport transport) {
        return new KugouProvider(directory, transport, "https://mobile.test", "https://search.test",
                "https://gateway.test", "https://lyrics.test", "https://web.test", "https://mweb.test");
    }
    private static final String HASH = "B3A52A7A958BF0AED0EBFBA2E9A818B7";
    private static final String SEARCH = """
            {"status":1,"data":{"total":30,"info":[
              {"hash":"b3a52a7a958bf0aed0ebfba2e9a818b7","filename":"周杰伦 - 晴天","songname":"晴天","singername":"周杰伦","duration":269,"album_id":"966846","album_audio_id":20505418}
            ]}}""";
    private static final String RANK_LIST = """
            {"status":1,"data":{"info":[{"rankid":8888,"rankname":"TOP500","imgurl":"http://imge.kugou.com/mcommon/{size}/rank.png","update_frequency":"每天","count":500}]}}""";
    private static final String RANK_SONG = """
            {"status":1,"errcode":0,"data":{"total":500,"info":[
              {"hash":"d4aa6a9d0b8c311eb5734db60ee2c9ed","filename":"张太保 - 借漫天的雪","songname":"借漫天的雪","singername":"张太保","duration":237,"album_id":"219599853"}
            ]}}""";
    private static final String SPECIALS = """
            {"status":1,"data":{"total":31,"has_next":true,"info":[
              {"specialid":9856614,"specialname":"热歌","songcount":523,"imgurl":"//imge.kugou.com/special.jpg"}
            ]}}""";
    private static final String SPECIAL_INFO = """
            {"status":1,"data":{"specialid":9856614,"specialname":"热歌","songcount":523,"imgurl":"http://imge.kugou.com/cover/{size}.jpg"}}""";
    private static final String SPECIAL_SONGS = """
            {"status":1,"data":{"total":523,"info":[
              {"hash":"3805214793174a9ad1a241afdaa14ad8","filename":"张妙格 - 我期待的不是雪","duration":166}
            ]}}""";
    private static final String GUEST = """
            {"status":0,"errcode":0,"songName":"晴天","singerName":"周杰伦","timeLength":269,"imgUrl":"http://imge.kugou.com/album/{size}.jpg","url":""}""";

    @Test void searchAndCatalogParsePublicResponses() throws Exception {
        AtomicReference<String> lastUrl = new AtomicReference<>();
        KugouProvider provider = provider((url, headers) -> {
            lastUrl.set(url);
            if (url.startsWith("https://search.test/api/v3/search/song")) return json(SEARCH);
            if (url.startsWith("https://mobile.test/api/v3/rank/list")) return json(RANK_LIST);
            if (url.startsWith("https://mobile.test/api/v3/category/special")) return json(SPECIALS);
            return new KugouProvider.Response(404, new byte[0]);
        });
        MusicProvider.Search search = provider.search("kugou", "周杰伦", 0, 3);
        assertTrue(lastUrl.get().contains("keyword=") && lastUrl.get().contains("page=1") && lastUrl.get().contains("pagesize=3"));
        assertEquals(1, search.tracks().size());
        assertTrue(search.hasNext());
        Track track = search.tracks().getFirst();
        assertEquals("kugou", track.ref().source);
        assertEquals(HASH, track.ref().nativeId);
        assertEquals("晴天", track.name);
        assertEquals(List.of("周杰伦"), track.artists);
        assertEquals(269_000, track.durationMs);

        MusicProvider.Catalog charts = provider.catalog("kugou", "charts", 0);
        MusicProvider.Playlist chart = charts.items().getFirst();
        assertEquals("8888", chart.id());
        assertEquals("TOP500", chart.name());
        assertEquals(500, chart.trackCount());
        assertEquals("https://imge.kugou.com/mcommon/300/rank.png", chart.coverUrl());
        assertTrue(provider.catalog("kugou", "charts", 1).items().isEmpty());

        MusicProvider.Catalog playlists = provider.catalog("kugou", "playlists", 0);
        assertTrue(playlists.hasNext());
        MusicProvider.Playlist playlist = playlists.items().getFirst();
        assertEquals("9856614", playlist.id());
        assertEquals("热歌", playlist.name());
        assertEquals("https://imge.kugou.com/special.jpg", playlist.coverUrl());
        assertEquals(523, playlist.trackCount());
        assertThrows(IllegalArgumentException.class, () -> provider.catalog("netease", "charts", 0));
        assertThrows(IllegalArgumentException.class, () -> provider.catalog("kugou", "bad", 0));
    }

    @Test void chartAndPlaylistPagesUseGatewayAndPublicEndpoints() throws Exception {
        AtomicReference<String> gatewayUrl = new AtomicReference<>();
        AtomicReference<Map<String, String>> gatewayHeaders = new AtomicReference<>();
        KugouProvider provider = provider((url, headers) -> {
            if (url.startsWith("https://mobile.test/api/v3/rank/list")) return json(RANK_LIST);
            if (url.startsWith("https://gateway.test/ocean/v6/rank/song")) {
                gatewayUrl.set(url); gatewayHeaders.set(headers);
                return json(RANK_SONG);
            }
            if (url.startsWith("https://mobile.test/api/v3/special/info")) return json(SPECIAL_INFO);
            if (url.startsWith("https://mobile.test/api/v3/special/song")) return json(SPECIAL_SONGS);
            if (url.startsWith("https://mobile.test/api/v3/category/special")) return json(SPECIALS);
            return new KugouProvider.Response(404, new byte[0]);
        });
        MusicProvider.PlaylistPage chart = provider.playlist("kugou", "charts", "8888", 0, 2);
        assertTrue(gatewayUrl.get().contains("rankid=8888") && gatewayUrl.get().contains("page=1") && gatewayUrl.get().contains("signature="));
        assertEquals(KugouProtocol.GATEWAY_UA, gatewayHeaders.get().get("User-Agent"));
        assertEquals("TOP500", chart.name());
        assertEquals(500, chart.trackCount());
        assertEquals(1, chart.tracks().size());
        assertEquals("借漫天的雪", chart.tracks().getFirst().name);
        assertEquals(List.of("张太保"), chart.tracks().getFirst().artists);
        assertTrue(chart.hasNext());

        MusicProvider.PlaylistPage playlist = provider.playlist("kugou", "playlists", "9856614", 0, 2);
        assertEquals("热歌", playlist.name());
        assertEquals("https://imge.kugou.com/cover/300.jpg", playlist.coverUrl());
        assertEquals(523, playlist.trackCount());
        assertEquals(1, playlist.tracks().size());
        Track song = playlist.tracks().getFirst();
        assertEquals("我期待的不是雪", song.name);
        assertEquals(List.of("张妙格"), song.artists);
        assertEquals(166_000, song.durationMs);
        assertEquals("3805214793174A9AD1A241AFDAA14AD8", song.ref().nativeId);
        assertTrue(playlist.hasNext());
        assertEquals(1, provider.playlistTracks("kugou", "playlists", "9856614", 1).size());
    }

    @Test void resolveRequiresKugouLoginAndReportsMissingAccount() throws Exception {
        KugouProvider provider = provider((url, headers) -> {
            if (url.startsWith("https://mweb.test/app/i/getSongInfo.php")) return json(GUEST);
            return new KugouProvider.Response(404, new byte[0]);
        });
        QueueEngine.RuleException missing = assertThrows(QueueEngine.RuleException.class,
                () -> provider.resolve(new SongRef("kugou", HASH)));
        assertEquals("Kugou login is missing; log in again", missing.getMessage());
        assertNull(KugouAccount.load(directory));
    }

    @Test void resolveUsesStoredAccountPlayUrlAndLyrics() throws Exception {
        writeAccount();
        String lrc = "\uFEFF[00:01.00]Hello\n";
        AtomicReference<Map<String, String>> webHeaders = new AtomicReference<>();
        KugouProvider provider = provider((url, headers) -> {
            if (url.startsWith("https://mweb.test/app/i/getSongInfo.php")) return json(GUEST);
            if (url.startsWith("https://web.test/play/songinfo")) {
                assertTrue(url.contains("hash=" + HASH) && url.contains("userid=12345") && url.contains("token=tok"));
                webHeaders.set(headers);
                return json("{\"status\":1,\"err_code\":0,\"data\":{\"play_url\":\"https://cdn.test/a.mp3\",\"timelength\":269000,\"extName\":\"mp3\",\"is_free_part\":0}}");
            }
            if (url.startsWith("https://lyrics.test/search")) return json("{\"status\":200,\"candidates\":[{\"id\":\"1\",\"accesskey\":\"key\"}]}");
            if (url.startsWith("https://lyrics.test/download")) return json("{\"status\":200,\"content\":\"" + Base64.getEncoder().encodeToString(lrc.getBytes(StandardCharsets.UTF_8)) + "\"}");
            return new KugouProvider.Response(404, new byte[0]);
        });
        MusicProvider.Audio audio = provider.resolve(new SongRef("kugou", HASH.toLowerCase()));
        assertTrue(webHeaders.get().get("Cookie").contains("kg_dfid=dfid"));
        assertEquals("https://cdn.test/a.mp3", audio.url());
        assertEquals("晴天", audio.track().name);
        assertEquals(List.of("周杰伦"), audio.track().artists);
        assertEquals(269_000, audio.track().durationMs);
        assertEquals("https://imge.kugou.com/album/300.jpg", audio.track().coverUrl);
        assertEquals("[00:01.00]Hello\n", audio.lrc());
        assertEquals("", audio.yrc());
    }

    @Test void resolveRejectsTrialSecurityCheckAndMissingLogin() throws Exception {
        writeAccount();
        KugouProvider trial = provider((url, headers) -> {
            if (url.startsWith("https://mweb.test/app/i/getSongInfo.php")) return json(GUEST);
            if (url.startsWith("https://web.test/play/songinfo"))
                return json("{\"status\":1,\"err_code\":0,\"data\":{\"play_url\":\"https://cdn.test/preview.mp3\",\"timelength\":30000,\"extName\":\"mp3\"}}");
            return new KugouProvider.Response(404, new byte[0]);
        });
        assertEquals("This song has no complete MP3 available for channel playback",
                assertThrows(QueueEngine.RuleException.class, () -> trial.resolve(new SongRef("kugou", HASH))).getMessage());

        KugouProvider security = provider((url, headers) -> {
            if (url.startsWith("https://mweb.test/app/i/getSongInfo.php")) return json(GUEST);
            if (url.startsWith("https://web.test/play/songinfo")) return json("{\"status\":0,\"err_code\":30020}");
            return new KugouProvider.Response(404, new byte[0]);
        });
        assertEquals("Kugou requires additional security verification. Please try again later.",
                assertThrows(QueueEngine.RuleException.class, () -> security.resolve(new SongRef("kugou", HASH))).getMessage());
    }

    @Test void songsReferencesAndAccountCookiesFollowKugouRules() throws Exception {
        SongRef ref = new SongRef("kugou", HASH.toLowerCase());
        assertEquals("kugou:" + HASH, ref.key());
        assertThrows(IllegalArgumentException.class, () -> new SongRef("kugou", "not-a-hash"));
        writeAccount();
        KugouAccount account = KugouAccount.load(directory);
        assertNotNull(account);
        assertEquals("12345", account.userId());
        assertTrue(account.cookieHeader("wwwapi.kugou.com").contains("kg_dfid=dfid"));
        assertFalse(account.cookieHeader("example.com").contains("kg_dfid=dfid"));
        assertFalse(KugouAccount.generation(directory).isEmpty());
    }

    private void writeAccount() throws Exception {
        Files.writeString(directory.resolve("kugou-account.json"), """
                {"source":"kugou","userId":"12345","token":"tok","deviceId":"0123456789abcdef0123456789abcdef","nickname":"Tester",
                 "cookies":[{"name":"kg_dfid","value":"dfid","domain":".kugou.com","path":"/","expires":0},
                            {"name":"t","value":"tok","domain":".kugou.com","path":"/","expires":0}]}""");
    }
}
