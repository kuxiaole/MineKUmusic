package me.sorihiko.dango.music

import org.junit.Assert.*
import org.junit.Test

class PlaylistLinksTest {
    @Test fun recognizesNetEaseAndQqLinksAndBareIds() {
        assertEquals(PlaylistLinks.Ref(MusicSource.NETEASE, "playlists", "3778678"),
            PlaylistLinks.parse("https://music.163.com/#/playlist?id=3778678", MusicSource.QQ))
        assertEquals(PlaylistLinks.Ref(MusicSource.NETEASE, "charts", "19723756"),
            PlaylistLinks.parse("https://music.163.com/discover/toplist?id=19723756", MusicSource.QQ))
        assertEquals(PlaylistLinks.Ref(MusicSource.QQ, "charts", "26"),
            PlaylistLinks.parse("https://y.qq.com/n/ryqq/toplist/26", MusicSource.NETEASE))
        assertEquals(PlaylistLinks.Ref(MusicSource.QQ, "playlists", "7594432774"),
            PlaylistLinks.parse("https://i.y.qq.com/n2/m/share/details/taoge.html?id=7594432774", MusicSource.NETEASE))
        assertEquals(PlaylistLinks.Ref(MusicSource.NETEASE, "playlists", "7594432774"),
            PlaylistLinks.parse("music.163.com/playlist?id=7594432774", MusicSource.QQ))
        assertEquals(PlaylistLinks.Ref(MusicSource.NETEASE, "playlists", "123"),
            PlaylistLinks.parse("  123  ", MusicSource.NETEASE))
        assertEquals(PlaylistLinks.Ref(MusicSource.QQ, "charts", "26"),
            PlaylistLinks.parse("26", MusicSource.QQ, "charts"))
        assertEquals(PlaylistLinks.Ref(MusicSource.KUGOU, "charts", "8888"),
            PlaylistLinks.parse("https://www.kugou.com/yy/rank/home/1-8888.html?from=rank", MusicSource.NETEASE))
        assertEquals(PlaylistLinks.Ref(MusicSource.KUGOU, "playlists", "9856614"),
            PlaylistLinks.parse("https://www.kugou.com/yy/special/single/9856614.html", MusicSource.QQ))
        assertEquals(PlaylistLinks.Ref(MusicSource.KUGOU, "playlists", "123456"),
            PlaylistLinks.parse("m.kugou.com/plist/list/123456?specialid=123456", MusicSource.NETEASE))
    }

    @Test fun rejectsPlainQueriesAndUnrelatedLinks() {
        assertNull(PlaylistLinks.parse("夜曲", MusicSource.NETEASE))
        assertNull(PlaylistLinks.parse("https://example.com/playlist?id=1", MusicSource.NETEASE))
        assertNull(PlaylistLinks.parse("https://music.163.com/", MusicSource.NETEASE))
        assertNull(PlaylistLinks.parse("0", MusicSource.NETEASE))
        assertNull(PlaylistLinks.parse("https://music.163.com/playlist?id=abc", MusicSource.NETEASE))
    }
}
