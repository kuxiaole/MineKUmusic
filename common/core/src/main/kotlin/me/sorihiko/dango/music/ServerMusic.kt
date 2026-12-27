package me.sorihiko.dango.music

import com.google.gson.JsonObject
import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.DangoMusic
import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.lyrics.Lyrics
import me.sorihiko.dango.lyrics.LyricsProvider
import me.sorihiko.dango.protocol.MusicProtocol
import java.util.Properties
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs

/** Network adapters and UI call this on the client thread. */
object ServerMusic {
    private const val MAX_BATCH_REFERENCES = 2000
    fun interface Transport { fun send(frame: ByteArray): Boolean }
    private var transport: Transport? = null
    private val assembler = MusicProtocol.Assembler()
    private val pending = LinkedHashMap<String, Pair<String, Long>>()
    private val settings = Properties()
    private val settingsWriter = Executors.newSingleThreadExecutor { r -> Thread(r, "Dango-ChannelSettings").apply { isDaemon = true } }
    private var settingsLoaded = false
    private val settingsFile get() = DangoMusic.instance.clientDir.resolve("server-music.properties").toFile()
    var connected = false; private set
    var available = false; private set
    var joined = false; private set
    @Volatile var locallyPaused = false; private set
    var channelName = "Server Music"; private set
    var serverId = ""; private set
    var playerId = ""; private set
    var canRequest = false; private set
    var canVote = false; private set
    var admin = false; private set
    var sources: List<MusicSource> = listOf(MusicSource.NETEASE); private set
    var searchSource = MusicSource.NETEASE; private set
    data class ServerLogin(val sessionId: String, val source: String, val state: String, val image: String, val expiresAt: Long, val shared: Boolean = false)
    var serverLogin: ServerLogin? = null; private set
    data class SharedAccount(val source: String, val generation: String, val state: String, val contributor: String,
                             val own: Boolean, val canShare: Boolean, val canRemove: Boolean, val free: Boolean, val graceUntil: Long, val busy: Boolean)
    var accountSharing = false; private set
    var accounts: List<SharedAccount> = emptyList(); private set
    private val dismissedLogins = LinkedHashSet<String>()
    var status = "Not connected to a server"; private set
    var current: MusicProtocol.Entry? = null; private set
    var listeners = 0; private set
    var votes = 0; private set
    var votesRequired = 1; private set
    var queue: List<MusicProtocol.Entry> = emptyList(); private set
    var queuePage = 0; private set
    var queueTotal = 0; private set
    var queueHasNext = false; private set
    var historyAvailable = false; private set
    var history: List<MusicProtocol.HistoryItem> = emptyList(); private set
    var historyPage = 0; private set
    var historyTotal = 0; private set
    val historyLoading get() = historyRequest.isNotEmpty() && pending.containsKey(historyRequest)
    val historyCurrent get() = historyAvailable && !historyLoading && historyRevision >= expectedHistoryRevision
    val channelPaused get() = playbackClock.paused
    var automatic = false; private set
    var searchResults: List<MusicProtocol.Track> = emptyList(); private set
    var searchPage = 0; private set
    var searchHasNext = false; private set
    var searching = false; private set
    data class PlaylistItem(val id: String, val name: String, val coverUrl: String, val trackCount: Int, val group: String)
    data class PlaylistPage(val source: String, val kind: String, val id: String, val name: String, val coverUrl: String,
                            val trackCount: Int, val tracks: List<MusicProtocol.Track>, val page: Int, val hasNext: Boolean)
    var catalogAvailable = false; private set
    var batchRequestAvailable = false; private set
    var batchLimit = 0; private set
    var catalogKind = ""; private set
    var catalogSource = "netease"; private set
    var catalogItems: List<PlaylistItem> = emptyList(); private set
    var catalogPage = 0; private set
    var catalogHasNext = false; private set
    var catalogLoading = false; private set
    var playlistView: PlaylistPage? = null; private set
    var playlistLoading = false; private set
    var batchRequesting = false; private set
    var lyrics: Lyrics? = null; private set
    var pendingPersonal: (() -> Unit)? = null; private set
    data class RequestConfirmation(val quoteId: String, val songId: Long, val songName: String, val amount: String,
                                   val currency: String, val expiresAt: Long, val remote: Boolean, val source: String = "netease", val nativeId: String = songId.toString(),
                                   val contribution: Boolean = false, val updated: Boolean = false)
    var pendingRequest: RequestConfirmation? = null; private set
    var requestingSong = false; private set
    var requestFeedback = ""; private set
    private var requestFeedbackUntil = 0L
    private var remoteConfirmation = false
    private var compactSnapshots = false
    private var paymentRequest = ""
    private var lastReceipt = ""
    private var quoteRequest = ""
    private var quotedSongId = 0L
    private var quotedSongRef: MusicProtocol.SongRef? = null
    private var quotedSongName = ""
    private var desired = false
    private var epoch = ""
    private var revision = -1L
    private var queueRevision = -1L
    private var expectedQueueRevision = -1L
    private var queueRequest = ""
    private var beforePageMs: Long? = null
    private var historyRequest = ""
    private var historyRevision = -1L
    private var expectedHistoryRevision = 0L
    private var historyRetryAt = 0L
    private var instance = ""
    private var playingInstance = ""
    private var retriedInstance = ""
    private data class PlaybackClock(val position: Long = 0, val sampledAt: Long = 0, val duration: Long = 0, val paused: Boolean = false, val ready: Boolean = false)
    @Volatile private var playbackClock = PlaybackClock()
    private var oneWayMs = 0L
    private var lastPing = 0L
    private var lastReceived = 0L
    private var lastSync = 0L
    private var searchRequest = ""
    private var lastQuery = ""
    private var catalogRequest = ""
    private var catalogKey = ""
    private var playlistRequest = ""
    private var batchRequest = ""
    private data class Personal(val queue: List<NeteaseTrack>, val index: Int, val position: Long, val paused: Boolean, val active: Boolean, val radio: (() -> List<NeteaseTrack>)?)
    private var personal: Personal? = null

    private var menuRequestedAt: Long? = null

    fun consumeMenuRequest(): Boolean {
        val requested = menuRequestedAt ?: return false
        menuRequestedAt = null
        return System.nanoTime() - requested < 2_000_000_000L
    }

    fun connectionOpened() {
        connected = true
        status = "Server music is not available"
    }
    fun playReady(sender: Transport) {
        transport = sender
        lastReceived = System.nanoTime()
        if (!settingsLoaded) {
            settingsLoaded = true
            try { if (settingsFile.exists()) settingsFile.reader(Charsets.UTF_8).use { settings.load(it) } }
            catch (e: Exception) { DangoLogger.warn("Could not read channel preferences: {}", e.toString()) }
        }
        hello()
    }
    fun configurationPhase() {
        menuRequestedAt = null
        transport = null; assembler.clear()
        historyRequest = ""; queueRequest = ""
        searching = false; searchRequest = ""
        if (batchRequesting) requestingSong = false
        resetCatalog(); resetPlaylist(); batchRequesting = false; batchRequest = ""
        pending.entries.removeAll { (key, operation) ->
            key != paymentRequest && when (operation.first) {
                "queue", "history", "search", "ping", "hello", "catalog", "playlist", "batchRequest", "batchSongs" -> true
                else -> false
            }
        }
    }
    private fun resetCatalog() {
        catalogKind = ""; catalogSource = "netease"; catalogItems = emptyList(); catalogPage = 0; catalogHasNext = false
        catalogLoading = false; catalogRequest = ""; catalogKey = ""
    }
    private fun resetPlaylist() {
        playlistView = null; playlistLoading = false; playlistRequest = ""
    }
    private fun resetHistory() {
        historyAvailable = false; history = emptyList(); historyPage = 0; historyTotal = 0
        historyRequest = ""; historyRevision = -1; expectedHistoryRevision = 0; historyRetryAt = 0
    }
    private fun resetChannelLists() {
        resetHistory()
        queue = emptyList(); queuePage = 0; queueTotal = 0; queueHasNext = false
        queueRevision = -1; expectedQueueRevision = -1; queueRequest = ""; beforePageMs = null
        automatic = false; current = null; playbackClock = PlaybackClock()
    }
    fun disconnected() {
        menuRequestedAt = null
        MusicPlayer.clearServerPrefetch()
        restorePersonal(pause = true)
        connected = false; available = false; desired = false; transport = null
        serverLogin = null; dismissedLogins.clear(); admin = false; sources = listOf(MusicSource.NETEASE)
        accountSharing = false; accounts = emptyList()
        assembler.clear(); pending.clear(); resetChannelLists(); searchResults = emptyList()
        searching = false; serverId = ""; revision = -1; instance = ""
        catalogAvailable = false; batchRequestAvailable = false; batchLimit = 0
        batchRequesting = false; batchRequest = ""
        resetCatalog(); resetPlaylist()
        pendingRequest = null; requestingSong = false; quoteRequest = ""; remoteConfirmation = false
        compactSnapshots = false; paymentRequest = ""; lastReceipt = ""
        requestFeedback = ""
        listeners = 0; votes = 0
        status = "Not connected to a server"
    }
    fun receive(frame: ByteArray) {
        try {
            val message = assembler.accept(frame) ?: return
            lastReceived = System.nanoTime()
            val body = message.getAsJsonObject("body") ?: return
            val type = MusicProtocol.string(message, "type", "")
            val rid = MusicProtocol.string(message, "requestId", "")
            var keepPending = false
            if (type != "welcome" && MusicProtocol.string(body, "serverId", "") != serverId) return
            when (type) {
                "welcome" -> {
                    val nextServer = MusicProtocol.string(body, "serverId", "")
                    val nextEpoch = MusicProtocol.string(body, "epoch", "")
                    if (serverId != nextServer || epoch != nextEpoch) {
                        menuRequestedAt = null
                        MusicPlayer.clearServerPrefetch()
                        pending.clear(); paymentRequest = ""; lastReceipt = ""; requestFeedback = ""
                        pendingRequest = null; requestingSong = false; quoteRequest = ""
                        restorePersonal(); resetChannelLists(); revision = -1; instance = ""
                        serverLogin = null; dismissedLogins.clear(); searchResults = emptyList(); searchRequest = ""; searching = false
                        batchRequesting = false; batchRequest = ""; resetCatalog(); resetPlaylist()
                        accounts = emptyList(); accountSharing = false
                        serverId = nextServer
                        epoch = nextEpoch
                        desired = settings.getProperty(serverId, "false").toBoolean()
                    }
                    available = true
                    channelName = MusicProtocol.string(body, "channelName", "Server Music")
                    playerId = MusicProtocol.string(body, "playerId", "")
                    canRequest = MusicProtocol.bool(body, "canRequest", false)
                    canVote = MusicProtocol.bool(body, "canVote", false)
                    admin = MusicProtocol.bool(body, "admin", false)
                    accountSharing = MusicProtocol.bool(body, "accountSharing", false)
                    if (!accountSharing) accounts = emptyList()
                    historyAvailable = MusicProtocol.bool(body, "history", false)
                    if (!historyAvailable) resetHistory()
                    catalogAvailable = MusicProtocol.bool(body, "catalog", false)
                    batchRequestAvailable = MusicProtocol.bool(body, "batchRequest", false)
                    val rawBatchLimit = MusicProtocol.number(body, "batchLimit", 0).toInt()
                    batchLimit = if (rawBatchLimit < 0) -1 else rawBatchLimit.coerceIn(0, 100)
                    if (!catalogAvailable) { resetCatalog(); resetPlaylist() }
                    if (!batchRequestAvailable) {
                        if (batchRequesting) requestingSong = false
                        batchRequesting = false; batchRequest = ""
                    }
                    sources = body.getAsJsonArray("sources")?.mapNotNull { item -> MusicSource.values().firstOrNull { it.key == item.asString } }
                        ?.takeIf { it.isNotEmpty() } ?: listOf(MusicSource.NETEASE)
                    searchSource = sources.firstOrNull { it.key == settings.getProperty("source.$serverId", "netease") } ?: sources.first()
                    remoteConfirmation = MusicProtocol.bool(body, "requestConfirmation", false)
                    compactSnapshots = MusicProtocol.bool(body, "compactSnapshots", false)
                    status = if (joined) "Listening to server music" else "Not joined"
                    val payment = body.getAsJsonObject("payment")
                    if (payment != null) {
                        val paymentId = MusicProtocol.string(payment, "requestId", "")
                        if (paymentId.isNotEmpty() && (paymentId != lastReceipt || paymentId == paymentRequest))
                            paymentFeedback(paymentId, payment)
                    } else if (MusicProtocol.bool(body, "paymentStatus", false) && paymentRequest.isNotEmpty()) {
                        pending.remove(paymentRequest); paymentRequest = ""; requestingSong = false; requestFeedback = ""
                    }
                    if (desired) send("subscribe")
                    requestQueue(queuePage)
                }
                "serverLogin" -> if (admin || accountSharing && MusicProtocol.bool(body, "shared", false)) {
                    val id = MusicProtocol.string(body, "sessionId", "")
                    val source = MusicProtocol.string(body, "source", "")
                    val state = MusicProtocol.string(body, "state", "")
                    val image = MusicProtocol.string(body, "image", "")
                    if (id.isNotEmpty() && id !in dismissedLogins && source in listOf("netease", "qq", "kugou") && image.length <= 512 * 1024)
                        serverLogin = ServerLogin(id, source, state, image,
                            System.nanoTime() + MusicProtocol.number(body, "expiresInMs", 0).coerceIn(0, 180000) * 1_000_000L, MusicProtocol.bool(body, "shared", false))
                }
                "openMenu" -> {
                    if (available && transport != null && epoch.isNotEmpty() && MusicProtocol.string(body, "epoch", "") == epoch)
                        menuRequestedAt = System.nanoTime()
                }
                "joinChannel" -> {
                    if (available && transport != null && MusicProtocol.string(body, "epoch", "") == epoch &&
                        !joined && pending.values.none { it.first == "subscribe" }) join()
                }
                "snapshot" -> {
                    if (MusicProtocol.number(body, "revision", -1) < revision) {
                        if (pending[rid]?.first == "ping") pending.remove(rid)
                        return
                    }
                    if (accountSharing && body.has("accounts")) accounts = body.getAsJsonArray("accounts")?.take(3)?.mapNotNull { item ->
                        val row = item.asJsonObject
                        val source = MusicProtocol.string(row, "source", "")
                        if (source !in listOf("netease", "qq", "kugou")) null else SharedAccount(source, MusicProtocol.string(row, "generation", ""),
                            MusicProtocol.string(row, "state", "checking"), MusicProtocol.string(row, "contributorName", "").take(64),
                            MusicProtocol.bool(row, "ownContribution", false), MusicProtocol.bool(row, "canShare", false),
                            MusicProtocol.bool(row, "canRemove", false), MusicProtocol.bool(row, "free", false),
                            System.nanoTime() + MusicProtocol.number(row, "graceRemainingMs", 0).coerceIn(0, 300000) * 1_000_000L, MusicProtocol.bool(row, "busy", false))
                    } ?: emptyList()
                    val sent = MusicProtocol.number(body, "sentNanos", 0)
                    if (sent > 0) oneWayMs = ((System.nanoTime() - sent) / 2_000_000L).coerceIn(0, 2000)
                    if (applyState(body)) {
                        if (desired && MusicProtocol.bool(body, "subscribed", false)) enter()
                        if (queueRevision < expectedQueueRevision && queueRequest !in pending) requestQueue(queuePage)
                    }
                }
                "audio" -> {
                    if (!joined || !desired || !applyState(body)) return
                    if (instance == playingInstance && !MusicProtocol.bool(body, "refresh", false)) return
                    val entry = current ?: return
                    val url = MusicProtocol.string(body, "url", "")
                    if (url.isEmpty()) return
                    val yrc = MusicProtocol.string(body, "yrc", "")
                    val lrc = MusicProtocol.string(body, "lrc", "")
                    val lines = LyricsProvider.parseYrc(yrc).ifEmpty { LyricsProvider.parseLrc(lrc) }
                    lyrics = if (lines.isEmpty()) null else Lyrics(lines, "server")
                    playingInstance = instance
                    MusicPlayer.playServerTrack(toTrack(entry.track), url, { expectedPosition() }, { playbackClock.paused || locallyPaused }, entry.entryId)
                }
                "prefetchAudio" -> {
                    if (!joined || !desired || MusicProtocol.string(body, "instance", "") != instance ||
                        MusicProtocol.number(body, "revision", -1) < revision) return
                    val entryId = MusicProtocol.string(body, "entryId", "")
                    val track = body.get("track")?.takeUnless { it.isJsonNull }
                        ?.let { MusicProtocol.GSON.fromJson(it, MusicProtocol.Track::class.java) } ?: return
                    if (entryId.isEmpty() || queueRevision == queueVersion(body) && queuePage == 0 && queue.firstOrNull()?.entryId != entryId) return
                    val url = MusicProtocol.string(body, "url", "")
                    if (url.isNotEmpty()) MusicPlayer.prefetchServerTrack(toTrack(track), url, entryId)
                }
                "queuePage" -> if (rid == queueRequest && pending[rid]?.first == "queue") {
                    val receivedRevision = queueVersion(body)
                    if (receivedRevision >= maxOf(queueRevision, expectedQueueRevision)) {
                        queueRevision = receivedRevision
                        beforePageMs = if (body.has("beforePageMs")) MusicProtocol.number(body, "beforePageMs", 0).coerceAtLeast(0) else null
                        queue = body.getAsJsonArray("entries").map { MusicProtocol.GSON.fromJson(it, MusicProtocol.Entry::class.java) }
                        queuePage = MusicProtocol.number(body, "page", 0).toInt()
                        queueTotal = MusicProtocol.number(body, "total", 0).toInt()
                        queueHasNext = MusicProtocol.bool(body, "hasNext", false)
                    } else requestQueue(MusicProtocol.number(body, "page", 0).toInt())
                }
                "historyPage" -> if (historyAvailable && rid == historyRequest && pending[rid]?.first == "history") {
                    val received = MusicProtocol.number(body, "historyRevision", -1)
                    if (received >= maxOf(historyRevision, expectedHistoryRevision)) {
                        history = body.getAsJsonArray("entries").take(MusicProtocol.PAGE_SIZE).map {
                            MusicProtocol.GSON.fromJson(it, MusicProtocol.HistoryItem::class.java)
                        }
                        historyPage = MusicProtocol.number(body, "page", 0).toInt().coerceAtLeast(0)
                        historyTotal = MusicProtocol.number(body, "total", 0).toInt().coerceAtLeast(0)
                        historyRevision = received
                        historyRetryAt = 0L
                    }
                }
                "searchResults" -> if (rid == searchRequest) {
                    searchResults = body.getAsJsonArray("tracks").map { MusicProtocol.GSON.fromJson(it, MusicProtocol.Track::class.java) }
                    searchPage = MusicProtocol.number(body, "page", 0).toInt()
                    searchHasNext = MusicProtocol.bool(body, "hasNext", false); searching = false
                }
                "catalogResults" -> if (rid == catalogRequest) {
                    catalogLoading = false
                    catalogSource = MusicProtocol.string(body, "source", catalogSource)
                    catalogKind = MusicProtocol.string(body, "kind", catalogKind)
                    catalogPage = MusicProtocol.number(body, "page", 0).toInt().coerceAtLeast(0)
                    catalogHasNext = MusicProtocol.bool(body, "hasNext", false)
                    catalogItems = body.getAsJsonArray("items")?.mapNotNull { item ->
                        if (!item.isJsonObject) return@mapNotNull null
                        val row = item.asJsonObject
                        val id = MusicProtocol.string(row, "id", "")
                        val name = MusicProtocol.string(row, "name", "")
                        if (id.isEmpty() || name.isEmpty()) null else PlaylistItem(id, name,
                            MusicProtocol.string(row, "coverUrl", ""), MusicProtocol.number(row, "trackCount", 0).toInt().coerceAtLeast(0),
                            MusicProtocol.string(row, "group", ""))
                    } ?: emptyList()
                    catalogKey = "$catalogSource|$catalogKind|$catalogPage"
                }
                "playlistTracks" -> if (rid == playlistRequest) {
                    playlistLoading = false
                    val source = MusicProtocol.string(body, "source", "")
                    val kind = MusicProtocol.string(body, "kind", "")
                    val id = MusicProtocol.string(body, "id", "")
                    if (source in listOf("netease", "qq") && kind in listOf("charts", "playlists") && id.isNotEmpty()) {
                        val tracks = body.getAsJsonArray("tracks")?.mapNotNull { item ->
                            runCatching { MusicProtocol.GSON.fromJson(item, MusicProtocol.Track::class.java) }.getOrNull()
                        } ?: emptyList()
                        playlistView = PlaylistPage(source, kind, id,
                            MusicProtocol.string(body, "name", ""), MusicProtocol.string(body, "coverUrl", ""),
                            MusicProtocol.number(body, "trackCount", 0).toInt().coerceAtLeast(0), tracks,
                            MusicProtocol.number(body, "page", 0).toInt().coerceAtLeast(0), MusicProtocol.bool(body, "hasNext", false))
                    }
                }
                "requestQuote" -> if (joined && (rid == quoteRequest || rid.startsWith("cmd:") ||
                        MusicProtocol.bool(body, "updated", false) && pending[rid]?.first in listOf("confirmRequest", "request"))) {
                    val songId = MusicProtocol.number(body, "songId", 0)
                    val song = MusicProtocol.songRef(body)
                    pendingRequest = RequestConfirmation(
                        MusicProtocol.string(body, "quoteId", ""), songId,
                        if (song == quotedSongRef) quotedSongName else "",
                        MusicProtocol.string(body, "amount", "0"), MusicProtocol.string(body, "currencyName", "KU\u5e01"),
                        System.nanoTime() + MusicProtocol.number(body, "expiresInMs", 60000).coerceIn(0, 60000) * 1_000_000L, true, song.source, song.nativeId,
                        MusicProtocol.string(body, "discountReason", "") == "contribution", MusicProtocol.bool(body, "updated", false))
                    quoteRequest = ""; requestingSong = false
                    requestFeedback = ""
                    pendingPersonal = null
                }
                "result" -> {
                    val action = pending[rid]?.first
                    val ok = MusicProtocol.bool(body, "ok", false)
                    val text = MusicProtocol.string(body, "message", "")
                    keepPending = MusicProtocol.bool(body, "pending", false)
                    if (keepPending && (rid.isBlank() || rid != paymentRequest && action != "confirmRequest" && action != "request")) return
                    if (text.isNotEmpty() && !(action == "subscribe" && ok && requestFeedback.isNotEmpty())) status = text
                    if (action == "subscribe") {
                        if (ok && desired) { enter(); remember(true) } else if (!ok) desired = false
                    }
                    if (action == "search" && rid == searchRequest) searching = false
                    if (action == "catalog" && rid == catalogRequest) catalogLoading = false
                    if (action == "playlist" && rid == playlistRequest) playlistLoading = false
                    if ((action == "batchRequest" || action == "batchSongs") && rid == batchRequest) {
                        batchRequesting = false
                        requestingSong = false
                        val added = MusicProtocol.number(body, "added", 0).toInt().coerceAtLeast(0)
                        val skipped = MusicProtocol.number(body, "skipped", 0).toInt().coerceAtLeast(0)
                        val failed = MusicProtocol.number(body, "failed", 0).toInt().coerceAtLeast(0)
                        val feedback = if (ok) batchFeedback(added, skipped, failed) else text
                        if (feedback.isNotEmpty()) {
                            status = feedback; requestFeedback = feedback
                            requestFeedbackUntil = System.nanoTime() + 15_000_000_000L
                        }
                    } else if (rid.isNotEmpty() && (rid == paymentRequest || keepPending)) {
                        paymentFeedback(rid, body)
                    } else if (paymentRequest.isEmpty() && (action == "quoteRequest" || action == "confirmRequest" || action == "request")) {
                        requestingSong = false; requestFeedback = text; requestFeedbackUntil = System.nanoTime() + 15_000_000_000L
                    }
                }
            }
            if (rid.isNotEmpty() && !keepPending) pending.remove(rid)
        } catch (e: Exception) { status = "Incompatible server music response"; DangoLogger.warn("Music channel response: {}", e.toString()) }
    }
    private fun paymentFeedback(rid: String, body: JsonObject) {
        if (paymentRequest.isNotEmpty() && paymentRequest != rid) pending.remove(paymentRequest)
        val waiting = MusicProtocol.bool(body, "pending", false)
        paymentRequest = if (waiting) rid else ""
        if (!waiting) {
            lastReceipt = rid
            pending.remove(rid)
        }
        requestingSong = waiting
        requestFeedback = MusicProtocol.string(body, "message", "")
        requestFeedbackUntil = System.nanoTime() + 15_000_000_000L
        status = requestFeedback
    }
    // Older servers only advertise the channel-wide revision.
    private fun queueVersion(body: JsonObject) = MusicProtocol.number(body, "queueRevision", MusicProtocol.number(body, "revision", -1))

    private fun applyState(body: JsonObject): Boolean {
        val rev = MusicProtocol.number(body, "revision", -1)
        if (rev < revision) return false
        revision = rev
        val nextInstance = MusicProtocol.string(body, "instance", "")
        if (instance != nextInstance) {
            instance = nextInstance; playingInstance = ""; retriedInstance = ""; lyrics = null
            if (joined) MusicPlayer.stop()
        }
        current = body.get("current")?.takeUnless { it.isJsonNull }?.let { MusicProtocol.GSON.fromJson(it, MusicProtocol.Entry::class.java) }
        automatic = MusicProtocol.bool(body, "automatic", false)
        expectedQueueRevision = maxOf(expectedQueueRevision, queueVersion(body))
        if (historyAvailable) {
            expectedHistoryRevision = maxOf(expectedHistoryRevision, MusicProtocol.number(body, "historyRevision", 0))
            historyTotal = MusicProtocol.number(body, "historySize", historyTotal.toLong()).toInt()
        }
        val paused = MusicProtocol.bool(body, "paused", false)
        val ready = MusicProtocol.bool(body, "ready", false)
        val position = MusicProtocol.number(body, "positionMs", 0) + if (!paused && ready) oneWayMs else 0
        playbackClock = PlaybackClock(position, System.nanoTime(), current?.track?.durationMs ?: 0, paused, ready)
        listeners = MusicProtocol.number(body, "listeners", 0).toInt()
        votes = MusicProtocol.number(body, "votes", 0).toInt()
        votesRequired = MusicProtocol.number(body, "votesRequired", 1).toInt()
        queueTotal = MusicProtocol.number(body, "queueSize", queueTotal.toLong()).toInt()
        return true
    }
    fun expectedPosition(): Long {
        val sample = playbackClock
        return (sample.position + if (!sample.paused && sample.ready) (System.nanoTime() - sample.sampledAt) / 1_000_000L else 0)
            .coerceIn(0, sample.duration)
    }
    fun tick() {
        val now = System.nanoTime()
        if (!requestingSong && now >= requestFeedbackUntil) requestFeedback = ""
        val expired = pending.filter { (id, operation) -> id != paymentRequest && now - operation.second > 60_000_000_000L }.keys
        if (expired.isNotEmpty()) {
            if (paymentRequest.isEmpty() && expired.any { pending[it]?.first in listOf("quoteRequest", "confirmRequest", "request") }) requestingSong = false
            if (expired.any { pending[it]?.first in listOf("batchRequest", "batchSongs") }) { requestingSong = false; batchRequesting = false; batchRequest = "" }
            if (searchRequest in expired) searching = false
            if (catalogRequest in expired) catalogLoading = false
            if (playlistRequest in expired) playlistLoading = false
            expired.forEach { pending.remove(it) }
            if (paymentRequest.isEmpty()) status = "Server music request timed out"
        }
        if (pendingRequest?.let { now >= it.expiresAt } == true) {
            pendingRequest = null; status = "The song request confirmation expired; please select the song again"
        }
        val interval = if (compactSnapshots && !joined) 10_000_000_000L else 2_000_000_000L
        if (available && transport != null && now - lastPing > interval) {
            lastPing = now
            send("ping", JsonObject().apply { addProperty("sentNanos", now) })
            if (lastReceived > 0 && now - lastReceived > 30_000_000_000L) {
                restorePersonal(); available = false; status = "Server music is not available"
            }
        }
        if (!available && transport != null && now - lastPing > 5_000_000_000L) { lastPing = now; hello() }
        if (!joined || playingInstance.isEmpty() || playingInstance != instance) return
        if (MusicPlayer.state == MusicPlayer.State.ERROR && retriedInstance != instance && transport != null) {
            if (send("refreshAudio", JsonObject().apply { addProperty("instance", instance) }).isNotEmpty()) retriedInstance = instance
        }
        if (now - lastSync < 1_000_000_000L || MusicPlayer.state == MusicPlayer.State.LOADING || MusicPlayer.state == MusicPlayer.State.ERROR) return
        lastSync = now
        val shouldPause = playbackClock.paused || locallyPaused
        if (shouldPause && MusicPlayer.state == MusicPlayer.State.PLAYING) MusicPlayer.togglePause()
        else if (!shouldPause && expectedPosition() < playbackClock.duration &&
            (MusicPlayer.state == MusicPlayer.State.PAUSED || abs(MusicPlayer.positionMs - expectedPosition()) > 750))
            MusicPlayer.syncTo(expectedPosition(), true)
    }
    fun join() {
        if (!available) { status = "Server music is not available"; return }
        desired = true; status = "Joining server music..."; send("subscribe")
    }
    fun leave() {
        cancelSongRequest()
        desired = false; remember(false); send("unsubscribe"); restorePersonal(); status = "Not joined"
    }
    private fun enter(): Unit = synchronized(MusicPlayer) {
        if (joined) return
        me.sorihiko.dango.party.ListenParty.serverChannelChanged(true)
        personal = Personal(MusicPlayer.queue.toList(), MusicPlayer.index, MusicPlayer.positionMs, MusicPlayer.state == MusicPlayer.State.PAUSED, MusicPlayer.active, MusicPlayer.radio)
        MusicPlayer.stop(); MusicPlayer.followMode = true; joined = true; locallyPaused = false
    }
    private fun restorePersonal(pause: Boolean = false) = synchronized(MusicPlayer) {
        val saved = personal; personal = null
        if (joined) {
            MusicPlayer.stop(); MusicPlayer.followMode = false
            MusicPlayer.clearServerPrefetch()
            if (saved != null) MusicPlayer.restoreQueue(saved.queue, saved.index, saved.position, pause || saved.paused, saved.active, saved.radio)
        }
        joined = false; locallyPaused = false; lyrics = null; playingInstance = ""; pendingPersonal = null
        pendingRequest = null; quoteRequest = ""; requestingSong = paymentRequest.isNotEmpty()
        batchRequesting = false; batchRequest = ""
        me.sorihiko.dango.party.ListenParty.serverChannelChanged(false)
    }
    private fun remember(value: Boolean) {
        if (serverId.isEmpty()) return
        settings.setProperty(serverId, value.toString())
        saveSettings()
    }
    private fun saveSettings() {
        val copy = Properties().apply { putAll(settings) }; val file = settingsFile
        settingsWriter.execute {
            try { file.parentFile.mkdirs(); file.writer(Charsets.UTF_8).use { copy.store(it, "Dango Music channel preferences") } }
            catch (e: Exception) { DangoLogger.warn("Could not save channel preference: {}", e.toString()) }
        }
    }
    private fun hello() {
        send("hello", JsonObject().apply {
            addProperty("openMenu", true)
            addProperty("chatJoin", true); addProperty("multiSource", true); addProperty("serverLogin", true)
            addProperty("accountSharing", true); addProperty("compactSnapshots", true); addProperty("paymentStatus", true)
        })
    }
    private fun send(type: String, body: JsonObject = JsonObject()): String {
        val sender = transport ?: return ""
        val id = UUID.randomUUID().toString()
        if (pending.size >= 128) return ""
        // A successful audio refresh arrives as a channel event without a request ID.
        if (type != "refreshAudio") pending[id] = type to System.nanoTime()
        for (frame in MusicProtocol.frames(MusicProtocol.message(type, id, body))) if (!sender.send(frame)) { pending.remove(id); return "" }
        return id
    }
    fun requestQueue(page: Int) {
        if (available) queueRequest = send("queue", JsonObject().apply { addProperty("page", page.coerceAtLeast(0)) })
    }
    fun queueWaitMs(index: Int): Long? {
        val prefix = beforePageMs ?: return null
        if (index !in queue.indices || queueRevision < expectedQueueRevision) return null
        var wait = prefix + playbackClock.duration - expectedPosition()
        for (i in 0 until index) wait += queue[i].track.durationMs
        return wait.coerceAtLeast(0)
    }
    fun refreshHistory() {
        if (historyRevision < expectedHistoryRevision && !historyLoading &&
            (historyRetryAt == 0L || System.nanoTime() - historyRetryAt >= 0)) requestHistory(historyPage)
    }
    fun requestHistory(page: Int) {
        if (!available || !historyAvailable || transport == null) return
        historyRequest = send("history", JsonObject().apply { addProperty("page", page.coerceAtLeast(0)) })
        historyRetryAt = System.nanoTime() + 1_000_000_000L
    }
    fun search(query: String, page: Int = 0) {
        if (!available || query.isBlank()) return
        lastQuery = query.take(120)
        searchRequest = send("search", JsonObject().apply { addProperty("query", lastQuery); addProperty("page", page.coerceAtLeast(0)); addProperty("source", searchSource.key) })
        searching = searchRequest.isNotEmpty()
        if (!searching) status = "Wait until you have connected to a backend server before searching"
    }
    fun searchPage(page: Int) = search(lastQuery, page)
    fun selectSearchSource(source: MusicSource) {
        if (source !in sources || source == searchSource) return
        searchSource = source; searchResults = emptyList(); searchPage = 0; searchHasNext = false; searchRequest = ""; searching = false
        resetCatalog(); resetPlaylist()
        settings.setProperty("source.$serverId", source.key); saveSettings()
    }
    fun refreshCatalog(kind: String) { requestCatalog(kind, 0) }
    fun ensureCatalog(kind: String) {
        if (!available || !catalogAvailable || transport == null) return
        if (kind != "charts" && kind != "playlists") return
        if (catalogKey == searchSource.key + "|" + kind + "|0") return
        requestCatalog(kind, 0)
    }
    fun catalogPage(kind: String, page: Int) {
        if (!available || !catalogAvailable || transport == null || catalogLoading) return
        requestCatalog(kind, page.coerceAtLeast(0))
    }
    private fun requestCatalog(kind: String, page: Int) {
        if (!available || !catalogAvailable || transport == null || catalogLoading) return
        if ((kind != "charts" && kind != "playlists") || page < 0) return
        catalogKind = kind; catalogSource = searchSource.key; catalogPage = page; catalogItems = emptyList(); catalogHasNext = false
        catalogLoading = true
        catalogKey = "$catalogSource|$kind|$page"
        catalogRequest = send("catalog", JsonObject().apply {
            addProperty("source", catalogSource); addProperty("kind", kind); addProperty("page", page)
        })
        if (catalogRequest.isEmpty()) { catalogLoading = false; status = "Server music is not available" }
    }
    fun openPlaylist(kind: String, id: String, source: MusicSource? = null) {
        if (!available || !catalogAvailable || transport == null) return
        val target = source ?: searchSource
        if (target !in sources) { status = "This source is not supported by the server channel"; return }
        if ((kind != "charts" && kind != "playlists") || id.isBlank()) return
        if (target != searchSource) selectSearchSource(target)
        playlistView = null; playlistLoading = true
        playlistRequest = send("playlist", JsonObject().apply {
            addProperty("source", searchSource.key); addProperty("kind", kind); addProperty("id", id); addProperty("page", 0)
        })
        if (playlistRequest.isEmpty()) { playlistLoading = false; status = "Server music is not available" }
    }
    fun playlistPage(page: Int) {
        val view = playlistView ?: return
        if (!available || transport == null || playlistLoading || page < 0) return
        playlistLoading = true
        playlistRequest = send("playlist", JsonObject().apply {
            addProperty("source", view.source); addProperty("kind", view.kind); addProperty("id", view.id); addProperty("page", page)
        })
        if (playlistRequest.isEmpty()) { playlistLoading = false; status = "Server music is not available" }
    }
    fun closePlaylist() {
        playlistView = null; playlistLoading = false; playlistRequest = ""
    }
    fun requestBatch() {
        val view = playlistView ?: return
        if (!batchReady()) return
        beginBatch("batchRequest", JsonObject().apply {
            addProperty("source", view.source); addProperty("kind", view.kind); addProperty("id", view.id)
        })
    }
    /** Pushes songs from the player's own playlists, recommendations or charts to the server queue. */
    fun requestBatchTracks(tracks: List<NeteaseTrack>): Boolean {
        if (!batchReady()) return false
        val limit = if (batchLimit < 0) MAX_BATCH_REFERENCES
            else maxOf(batchLimit * 2, 20).coerceAtMost(MAX_BATCH_REFERENCES)
        val refs = tracks.asSequence()
            .filter { canRequestTrack(it) && !it.cloud && it.nativeId.isNotBlank() }
            .map { MusicProtocol.SongRef(it.source.key, it.nativeId) }
            .distinct().take(limit).toList()
        if (refs.isEmpty()) return batchRejected("No songs from this playlist can be added")
        beginBatch("batchSongs", JsonObject().apply { add("tracks", MusicProtocol.GSON.toJsonTree(refs)) })
        return batchRequest.isNotEmpty()
    }
    private fun batchReady(): Boolean {
        if (!joined) return batchRejected("Join the channel before requesting a song")
        if (!canRequest) return batchRejected("You do not have permission to request songs")
        if (!batchRequestAvailable) return batchRejected("Playlist batch requests are disabled")
        if (requestingSong || batchRequesting || pendingRequest != null) return batchRejected("A song request is already being processed")
        if (transport == null) return batchRejected("Wait until you have connected to a backend server before requesting a song")
        return true
    }
    private fun batchRejected(message: String): Boolean {
        status = message; requestFeedback = message; requestFeedbackUntil = System.nanoTime() + 15_000_000_000L
        return false
    }
    private fun beginBatch(type: String, body: JsonObject) {
        pendingPersonal = null; requestingSong = true; batchRequesting = true
        status = "Adding songs to the queue..."; requestFeedback = status; requestFeedbackUntil = System.nanoTime() + 15_000_000_000L
        batchRequest = send(type, body)
        if (batchRequest.isEmpty()) { requestingSong = false; batchRequesting = false; status = "Server music is not available" }
    }
    private fun batchFeedback(added: Int, skipped: Int, failed: Int): String {
        val parts = ArrayList<String>()
        if (added > 0) parts += I18n.format("Added %d songs to the queue", added)
        if (skipped > 0) parts += I18n.format("Skipped %d duplicates", skipped)
        if (failed > 0) parts += I18n.format("Failed to add %d songs", failed)
        return parts.ifEmpty { listOf(I18n.text("No songs from this playlist can be added")) }.joinToString(" · ")
    }
    fun canRequestTrack(track: NeteaseTrack) = track.source in sources
    fun requestSong(track: NeteaseTrack) {
        if (!canRequestTrack(track)) { status = "This source is not supported by the server channel"; return }
        requestSong(MusicProtocol.SongRef(track.source.key, track.nativeId), track.name)
    }
    fun requestSong(track: MusicProtocol.Track) = requestSong(track.ref(), track.name)
    fun requestSong(id: Long, name: String = "") = requestSong(MusicProtocol.SongRef("netease", id.toString()), name)
    private fun requestSong(song: MusicProtocol.SongRef, name: String) {
        val id = song.legacyId()
        if (!joined) { status = "Join the channel before requesting a song"; return }
        if (!canRequest) { status = "You do not have permission to request songs"; return }
        if (requestingSong || pendingRequest != null) { status = "A song request is already being processed"; return }
        if (transport == null) { status = "Wait until you have connected to a backend server before requesting a song"; return }
        pendingPersonal = null; quotedSongId = id; quotedSongName = name; quotedSongRef = song
        if (remoteConfirmation) {
            status = "Getting the song request price..."; requestingSong = true
            quoteRequest = send("quoteRequest", JsonObject().apply { MusicProtocol.songFields(this, song) })
            if (quoteRequest.isEmpty()) { requestingSong = false; status = "Server music is not available" }
        } else pendingRequest = RequestConfirmation("", id, name, "0", "KU\u5e01", System.nanoTime() + 60_000_000_000L, false, song.source, song.nativeId)
    }
    fun confirmSongRequest() {
        val quote = pendingRequest ?: return
        if (!joined || !available || transport == null || System.nanoTime() >= quote.expiresAt) {
            pendingRequest = null; status = "The song request confirmation expired; please select the song again"; return
        }
        pendingRequest = null; requestingSong = true; status = "Adding song..."
        requestFeedback = status
        val rid = if (quote.remote) send("confirmRequest", JsonObject().apply { addProperty("quoteId", quote.quoteId) })
            else send("request", JsonObject().apply { MusicProtocol.songFields(this, MusicProtocol.SongRef(quote.source, quote.nativeId)) })
        if (rid.isEmpty()) { requestingSong = false; status = "Server music is not available" }
    }
    fun cancelSongRequest() {
        val quote = pendingRequest
        pendingRequest = null
        if (quote != null || quoteRequest.isNotEmpty()) requestFeedback = ""
        if (quoteRequest.isNotEmpty()) { quoteRequest = ""; requestingSong = false }
        if (quote?.remote == true) send("cancelRequest", JsonObject().apply { addProperty("quoteId", quote.quoteId) })
    }
    fun withdraw(entryId: String) { send("withdraw", JsonObject().apply { addProperty("entryId", entryId) }) }
    fun vote() { if (joined && canVote) send("vote", JsonObject().apply { addProperty("instance", instance) }) }
    fun togglePause() {
        if (!joined) { MusicPlayer.togglePause(); return }
        locallyPaused = !locallyPaused
        if (locallyPaused && MusicPlayer.state == MusicPlayer.State.PLAYING) MusicPlayer.togglePause()
        else if (!locallyPaused && !playbackClock.paused) MusicPlayer.syncTo(expectedPosition(), true)
    }
    fun next() { if (joined) vote() else MusicPlayer.next() }
    fun previous() { if (!joined) MusicPlayer.prev() }
    fun seek(ms: Long) { if (!joined) MusicPlayer.seek(ms) }
    fun playPersonal(tracks: List<NeteaseTrack>, index: Int, radio: (() -> List<NeteaseTrack>)? = null) {
        val action = { MusicPlayer.playQueue(tracks, index, radio) }
        if (joined) pendingPersonal = action else action()
    }
    fun confirmPersonal() { val action = pendingPersonal ?: return; leave(); action() }
    fun cancelPersonal() { pendingPersonal = null }
    fun closeServerLogin() {
        val login = serverLogin ?: return
        serverLogin = null; dismissedLogins.add(login.sessionId)
        while (dismissedLogins.size > 8) dismissedLogins.remove(dismissedLogins.first())
        send("cancelLogin", JsonObject().apply { addProperty("sessionId", login.sessionId); addProperty("source", login.source) })
    }
    fun shareAccount(account: SharedAccount) {
        if (!accountSharing || !account.canShare || account.busy || serverLogin != null) return
        send("contributeAccount", JsonObject().apply { addProperty("source", account.source); addProperty("generation", account.generation) })
    }
    fun withdrawAccount(account: SharedAccount) {
        if (!accountSharing || !account.canRemove || account.busy) return
        send("withdrawAccount", JsonObject().apply { addProperty("source", account.source); addProperty("generation", account.generation) })
    }
    fun toTrack(track: MusicProtocol.Track): NeteaseTrack {
        val song = track.ref()
        val source = MusicSource.values().first { it.key == song.source }
        return NeteaseTrack(track.id, track.name, track.artists, track.durationMs, track.coverUrl, source, song.nativeId)
    }
}
