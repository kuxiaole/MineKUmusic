package me.sorihiko.dango.music

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.URL

class ServerAudioDownloadTest {
    private val publicLookup: (String) -> Array<InetAddress> = { arrayOf(InetAddress.getByName("8.8.8.8")) }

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
