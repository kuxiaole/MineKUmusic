package me.sorihiko.dango.music

import com.google.gson.JsonObject
import java.net.CookieManager

/** One explicit account context per caller; never consults client storage. */
class QqApi(private val account: NativeAccount?) {
    @JvmOverloads
    fun cgi(module: String, method: String, params: JsonObject, ct: Int = 19, cv: Int = 2201, platform: String = ""): JsonObject {
        val payload = JsonObject().apply {
            add("comm", JsonObject().apply {
                addProperty("ct", ct); addProperty("cv", cv)
                if (platform.isNotEmpty()) addProperty("platform", platform)
                if (account != null) {
                    val key = CookieValues.cookie(account.cookies, "qqmusic_key")
                    addProperty("uin", account.userId); addProperty("authst", key)
                    addProperty("g_tk", CookieValues.hash33(key)); addProperty("tmeLoginType", account.loginType)
                }
            })
            add("req_0", JsonObject().apply { addProperty("module", module); addProperty("method", method); add("param", params) })
        }
        val root = AuthHttp.request(MusicSource.QQ, "https://u.y.qq.com/cgi-bin/musicu.fcg",
            account?.cookies ?: CookieManager(), payload.toString(), "application/json").json()
        val block = root.obj("req_0")
        if (!root.has("code") || root.number("code") != 0L || block == null || !block.has("code") || block.number("code") != 0L)
            throw SourceAccessException("QQ Music request failed. Please retry or log in again.")
        val data = block.obj("data") ?: throw SourceAccessException("QQ Music returned an incomplete response. Please retry.")
        if (data.has("code") && data.number("code") != 0L) throw SourceAccessException("QQ Music request failed. Please retry or log in again.")
        return data
    }

    private fun json(url: String): JsonObject = if (account == null) SourceHttp.json(url, "https://y.qq.com/")
        else AuthHttp.request(MusicSource.QQ, url, account.cookies).json()

    class Search(val tracks: List<NeteaseTrack>, val hasNext: Boolean)
    fun search(query: String, page: Int, size: Int): Search {
        require(page in 0..100 && size in 1..40)
        val response = json("https://c.y.qq.com/soso/fcgi-bin/client_search_cp?format=json&p=${page + 1}&n=$size&w=${SourceHttp.enc(query)}")
        if (!response.has("code") || response.number("code") != 0L) throw SourceAccessException("QQ Music search failed. Please retry.")
        val songs = response.obj("data")?.obj("song") ?: return Search(emptyList(), false)
        val tracks = songs.array("list").mapNotNull { if (it.isJsonObject) parseTrack(it.asJsonObject) else null }
        return Search(tracks, songs.number("totalnum") > (page + 1L) * size)
    }

    fun detail(mid: String): NeteaseTrack {
        require(mid.matches(Regex("[A-Za-z0-9]{1,64}")))
        val data = cgi("music.pf_song_detail_svr", "get_song_detail_yqq", JsonObject().apply { addProperty("song_mid", mid) })
        return data.obj("track_info")?.let(::parseTrack)?.takeIf { it.nativeId == mid }
            ?: throw SourceAccessException("QQ Music song not found")
    }
    /** Entry in a charts or recommended-playlists catalog. */
    class CatalogItem(val id: String, val name: String, val coverUrl: String, val trackCount: Int, val group: String)
    class CatalogResult(val items: List<CatalogItem>, val hasNext: Boolean)
    class PlaylistDetail(val id: String, val name: String, val coverUrl: String, val trackCount: Int, val tracks: List<NeteaseTrack>, val hasNext: Boolean)
    /** Public charts or recommended playlists; page is zero-based. */
    fun catalog(kind: String, page: Int, size: Int): CatalogResult {
        require(page in 0..100 && size in 1..50)
        return when (kind) {
            "charts" -> {
                if (page > 0) return CatalogResult(emptyList(), false)
                val data = cgi("musicToplist.ToplistInfoServer", "GetAll", JsonObject())
                val items = data.array("group").flatMap { groupElement ->
                    val group = groupElement.takeIf { it.isJsonObject }?.asJsonObject ?: return@flatMap emptyList()
                    val groupName = cleanSourceText(group.text("groupName"))
                    group.array("toplist").mapNotNull { element ->
                        val row = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                        val id = row.number("topId").takeIf { it > 0 } ?: return@mapNotNull null
                        val name = cleanSourceText(row.text("title"))
                        if (name.isEmpty()) return@mapNotNull null
                        val cover = row.text("frontPicUrl").ifEmpty { row.text("headPicUrl").ifEmpty { row.text("mbFrontPicUrl") } }
                        CatalogItem(id.toString(), name, secure(cover), row.number("totalNum").toInt().coerceAtLeast(0), groupName)
                    }
                }
                CatalogResult(items, false)
            }
            "playlists" -> {
                val data = cgi("music.playlist.PlaylistSquare", "GetRecommendFeed", JsonObject().apply {
                    addProperty("From", page * size)
                    addProperty("Size", size)
                })
                val items = data.array("List").mapNotNull { element ->
                    val basic = element.takeIf { it.isJsonObject }?.asJsonObject?.obj("Playlist")?.obj("basic") ?: return@mapNotNull null
                    val id = basic.number("tid").takeIf { it > 0 } ?: return@mapNotNull null
                    val name = cleanSourceText(basic.text("title"))
                    if (name.isEmpty()) return@mapNotNull null
                    val cover = basic.obj("cover")?.let { it.text("medium_url").ifEmpty { it.text("small_url").ifEmpty { it.text("big_url") } } }.orEmpty()
                    CatalogItem(id.toString(), name, secure(cover), basic.number("song_cnt").toInt().coerceAtLeast(0), "")
                }
                val more = data.get("HasMore")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
                CatalogResult(items, more)
            }
            else -> throw IllegalArgumentException("Invalid playlist")
        }
    }
    /** One page of a public QQ Music chart or playlist. */
    fun playlist(kind: String, id: Long, page: Int, size: Int): PlaylistDetail {
        require(id > 0 && page in 0..100 && size in 1..50)
        val offset = page * size
        return when (kind) {
            "charts" -> {
                val data = cgi("music.musicToplist.Toplist", "GetDetail", JsonObject().apply {
                    addProperty("topId", id); addProperty("offset", offset); addProperty("num", size); addProperty("preview", false)
                })
                val meta = data.obj("data") ?: throw SourceAccessException("QQ Music returned an incomplete response. Please retry.")
                val raw = data.array("songInfoList")
                val tracks = raw.mapNotNull { element -> if (element.isJsonObject) parseTrack(element.asJsonObject) else null }.filter(::playable)
                val title = cleanSourceText(meta.text("title"))
                if (title.isEmpty()) throw SourceAccessException("Playlist not found")
                val cover = meta.text("frontPicUrl").ifEmpty { meta.text("headPicUrl").ifEmpty { meta.text("mbFrontPicUrl") } }
                val total = meta.number("totalNum").toInt().coerceAtLeast(0)
                PlaylistDetail(id.toString(), title, secure(cover), total, tracks, raw.size() > 0 && offset + raw.size() < total)
            }
            "playlists" -> {
                val data = cgi("music.srfDissInfo.aiDissInfo", "uniform_get_Dissinfo", JsonObject().apply {
                    addProperty("disstid", id); addProperty("enc_host_uin", ""); addProperty("tag", 1); addProperty("userinfo", 1)
                    addProperty("song_begin", offset); addProperty("song_num", size); addProperty("onlysonglist", 0)
                })
                val info = data.obj("dirinfo") ?: throw SourceAccessException("Playlist not found")
                val title = cleanSourceText(info.text("title"))
                if (title.isEmpty()) throw SourceAccessException("Playlist not found")
                val raw = data.array("songlist")
                val tracks = raw.mapNotNull { element -> if (element.isJsonObject) parseTrack(element.asJsonObject) else null }.filter(::playable)
                val total = info.number("songnum").toInt().coerceAtLeast(0)
                PlaylistDetail(id.toString(), title, secure(info.text("picurl")), total, tracks, raw.size() > 0 && offset + raw.size() < total)
            }
            else -> throw IllegalArgumentException("Invalid playlist")
        }
    }
    /** First tracks of a public QQ Music chart or playlist, used before batch queueing. */
    fun playlistTracks(kind: String, id: Long, limit: Int): List<NeteaseTrack> {
        require(id > 0 && limit in 1..2000)
        val tracks = ArrayList<NeteaseTrack>()
        var offset = 0
        while (tracks.size < limit && offset < limit * 2) {
            val take = minOf(limit - tracks.size, 100)
            val raw = when (kind) {
                "charts" -> {
                    val data = cgi("music.musicToplist.Toplist", "GetDetail", JsonObject().apply {
                        addProperty("topId", id); addProperty("offset", offset); addProperty("num", take); addProperty("preview", false)
                    })
                    data.array("songInfoList")
                }
                "playlists" -> {
                    val data = cgi("music.srfDissInfo.aiDissInfo", "uniform_get_Dissinfo", JsonObject().apply {
                        addProperty("disstid", id); addProperty("enc_host_uin", ""); addProperty("tag", 1); addProperty("userinfo", 1)
                        addProperty("song_begin", offset); addProperty("song_num", take); addProperty("onlysonglist", 0)
                    })
                    data.array("songlist")
                }
                else -> throw IllegalArgumentException("Invalid playlist")
            }
            val page = raw.mapNotNull { element -> if (element.isJsonObject) parseTrack(element.asJsonObject) else null }.filter(::playable)
            tracks.addAll(page)
            if (raw.size() == 0 || raw.size() < take) break
            offset += raw.size()
        }
        return tracks.take(limit)
    }
    private fun playable(track: NeteaseTrack): Boolean = track.durationMs > 0 && track.name.isNotBlank()
    private fun secure(url: String): String = if (url.startsWith("http://")) "https://" + url.substring(7) else url
    fun audio(track: NeteaseTrack): SourceAudio? = QqPlayback().resolve(track, account)
    fun lyrics(mid: String): List<SourceLyricLine> {
        try {
            val data = cgi("music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", JsonObject().apply {
                addProperty("songMid", mid); addProperty("type", 1)
                for (key in listOf("lrc_t", "qrc_t", "roma", "roma_t", "trans", "trans_t")) addProperty(key, 0)
                addProperty("crypt", 1); addProperty("qrc", 1)
            })
            val lines = QqLyrics.decode(data.text("lyric"))
            if (lines.isNotEmpty()) return lines
        } catch (_: Exception) { }
        return SourceLyrics.parseLrc(json("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?format=json&nobase64=1&songmid=${SourceHttp.enc(mid)}").text("lyric"))
    }
    companion object {
        @JvmStatic fun parseTrack(song: JsonObject): NeteaseTrack? {
            val mid = song.text("songmid").ifEmpty { song.text("mid") }
            if (!mid.matches(Regex("[A-Za-z0-9]{1,64}"))) return null
            val album = song.text("albummid").ifEmpty {
                song.obj("album")?.text("mid").orEmpty().ifEmpty {
                    song.text("album").takeIf { it.matches(Regex("[A-Za-z0-9]{1,64}")) }.orEmpty()
                }
            }
            return NeteaseTrack(SourceIdentity.stableId(MusicSource.QQ, mid),
                cleanSourceText(song.text("songname").ifEmpty { song.text("title").ifEmpty { song.text("name") } }),
                song.array("singer").mapNotNull { it.takeIf { it.isJsonObject }?.asJsonObject?.text("name")?.let(::cleanSourceText) },
                song.number("interval") * 1000,
                if (album.isEmpty()) "" else "https://y.gtimg.cn/music/photo_new/T002R300x300M000$album.jpg",
                MusicSource.QQ, mid, song.text("strMediaMid").ifEmpty { song.text("media_mid").ifEmpty {
                    song.obj("file")?.text("media_mid").orEmpty().ifEmpty { mid }
                } }, album).apply {
                    artistIds = song.array("singer").filter { it.isJsonObject }.map { it.asJsonObject.text("mid") }
                    sourceSongId = song.number("songid").takeIf { it > 0 } ?: song.number("id").takeIf { it > 0 } ?: 0L
                    if (album.isNotEmpty()) albumName = cleanSourceText(song.text("albumname").ifEmpty {
                        song.obj("album")?.let { it.text("name").ifEmpty { it.text("title") } }.orEmpty()
                    })
                }
        }
    }
}
