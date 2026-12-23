package me.sorihiko.dango.music

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.URL

class ServerAudioDownloadTest {
    private val publicLookup: (String) -> Array<InetAddress> = { arrayOf(InetAddress.getByName("8.8.8.8")) }
    private val proxyLookup: (String) -> Array<InetAddress> = { host ->
        val ip = when (host) {
            "m10.music.126.net" -> "198.18.0.131"
            "music.163.com" -> "198.18.0.57"
            "isure.stream.qqmusic.qq.com" -> "198.18.0.123"
            "y.qq.com" -> "198.18.0.149"
            else -> error("Unexpected DNS lookup: $host")
        }
        arrayOf(InetAddress.getByName(ip))
    }

    @Test fun syntheticDnsUsesVerifiedHttpsAndKeepsEncodedPlaybackParameters() {
        val file = "/audio%2Btrack.mp3?key=a%2Fb+z%3D&part=2"
        val netease = ServerAudioDownload.approved("http://m10.music.126.net:80$file", proxyLookup)
        assertEquals("https://m10.music.126.net$file", netease!!.toExternalForm())
        val qq = ServerAudioDownload.approved("https://isure.stream.qqmusic.qq.com$file", proxyLookup)
        assertEquals("https://isure.stream.qqmusic.qq.com$file", qq!!.toExternalForm())
        assertEquals(qq.toExternalForm(), ServerAudioDownload.redirect(qq, "http://isure.stream.qqmusic.qq.com$file", proxyLookup)?.toExternalForm())
        assertNull(ServerAudioDownload.redirect(netease, "http://198.18.0.131$file", proxyLookup))
        assertNull(ServerAudioDownload.redirect(qq, "https://example.invalid$file", proxyLookup))
    }

    @Test fun refusesAmbiguousDnsAndUnconfirmedSyntheticAnswers() {
        val url = "https://m10.music.126.net/audio.mp3"
        val fake = InetAddress.getByName("198.18.0.131")
        assertNull(ServerAudioDownload.approved(url) { arrayOf(fake) })
        assertNull(ServerAudioDownload.approved(url) { arrayOf(fake, InetAddress.getByName("192.168.1.10")) })
        assertNull(ServerAudioDownload.approved(url) { if (it == "music.163.com") publicLookup(it) else arrayOf(fake) })
        assertNull(ServerAudioDownload.approved("http://m10.music.126.net:8080/audio.mp3", proxyLookup))
        assertEquals(url, ServerAudioDownload.approved(url, publicLookup)?.toExternalForm())
    }

    @Test fun permitsKnownMusicCdnsAndRejectsUntrustedDestinations() {
        assertNotNull(ServerAudioDownload.approved("https://m10.music.126.net/song.mp3", publicLookup))
        assertNotNull(ServerAudioDownload.approved("https://isure.stream.qqmusic.qq.com/song.mp3", publicLookup))
        assertNotNull(ServerAudioDownload.approved("https://streamoc.music.tc.qq.com/song.mp3", publicLookup))
        for (url in listOf(
            "http://127.0.0.1/admin", "http://user:pass@m10.music.126.net/song.mp3",
            "https://attacker.invalid/song.mp3", "https://m10.music.126.net:8443/song.mp3"
        )) assertNull(url, ServerAudioDownload.approved(url, publicLookup))
    }

    @Test fun rejectsPrivateDnsAnswersAndUnsafeRedirectTargets() {
        val privateLookup: (String) -> Array<InetAddress> = { arrayOf(InetAddress.getByName("192.168.1.10")) }
        assertNull(ServerAudioDownload.approved("https://m10.music.126.net/song.mp3", privateLookup))

        val source = URL("https://m10.music.126.net/song.mp3")
        assertNull(ServerAudioDownload.redirect(source, "http://127.0.0.1/latest", publicLookup))
        assertNull(ServerAudioDownload.redirect(source, "//attacker.invalid/song.mp3", publicLookup))
        assertNotNull(ServerAudioDownload.redirect(source, "/renewed.mp3", publicLookup))
    }
}
