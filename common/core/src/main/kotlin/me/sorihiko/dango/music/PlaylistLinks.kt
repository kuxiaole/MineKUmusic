package me.sorihiko.dango.music

/** Recognizes playlist and chart share links or bare IDs pasted into the request field. */
object PlaylistLinks {
    data class Ref(val source: MusicSource, val kind: String, val id: String)

    fun parse(text: String, current: MusicSource, preferredKind: String = "playlists"): Ref? {
        val raw = text.trim()
        if (raw.isEmpty() || raw.length > 400) return null
        if (raw.matches(Regex("[1-9][0-9]{0,18}"))) {
            return Ref(current, if (preferredKind == "charts") "charts" else "playlists", raw)
        }
        val lower = raw.lowercase()
        val address = when {
            lower.startsWith("http://") || lower.startsWith("https://") -> raw
            lower.contains("music.163.com") || lower.contains("y.qq.com") || lower.contains("kugou.com") -> "https://$raw"
            else -> return null
        }
        val uri = runCatching { java.net.URI(address) }.getOrNull() ?: return null
        val host = uri.host?.lowercase().orEmpty()
        val all = address.lowercase()
        if (host == "music.163.com" || host.endsWith(".music.163.com")) {
            val id = Regex("(?:^|[?&#])id=([0-9]{1,19})").find(all)?.groupValues?.get(1) ?: return null
            return Ref(MusicSource.NETEASE, if (all.contains("toplist")) "charts" else "playlists", id)
        }
        if (host == "y.qq.com" || host.endsWith(".y.qq.com")) {
            val chart = Regex("toplist/([0-9]{1,19})").find(all)?.groupValues?.get(1)
            if (chart != null) return Ref(MusicSource.QQ, "charts", chart)
            val playlist = Regex("playlist/([0-9]{1,19})").find(all)?.groupValues?.get(1)
                ?: Regex("(?:^|[?&#])id=([0-9]{1,19})").find(all)?.groupValues?.get(1)
            if (playlist != null) return Ref(MusicSource.QQ, "playlists", playlist)
        }
        if (host == "kugou.com" || host.endsWith(".kugou.com")) {
            val chart = Regex("(?:rankid=|home/[0-9]+-)([0-9]{1,19})").find(all)?.groupValues?.get(1)
            if (chart != null) return Ref(MusicSource.KUGOU, "charts", chart)
            val playlist = Regex("special/single/([0-9]{1,19})").find(all)?.groupValues?.get(1)
                ?: Regex("specialid=([0-9]{1,19})").find(all)?.groupValues?.get(1)
            if (playlist != null) return Ref(MusicSource.KUGOU, "playlists", playlist)
        }
        return null
    }
}
