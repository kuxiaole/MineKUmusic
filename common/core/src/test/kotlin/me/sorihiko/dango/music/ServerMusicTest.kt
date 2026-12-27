package me.sorihiko.dango.music

import com.google.gson.JsonObject
import me.sorihiko.dango.DangoMusic
import me.sorihiko.dango.platform.Platform
import me.sorihiko.dango.protocol.MusicProtocol
import me.sorihiko.dango.party.ListenParty
import me.sorihiko.dango.party.PartyRequest
import org.junit.Assert.*
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.lang.reflect.Proxy
import com.sun.net.httpserver.HttpServer
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ServerMusicTest {
    companion object {
        @BeforeClass @JvmStatic fun initialize() {
            val directory = Files.createTempDirectory("dango-channel-test-")
            val platform = Proxy.newProxyInstance(Platform::class.java.classLoader, arrayOf(Platform::class.java)) { _, method, _ ->
                when (method.name) {
                    "getConfigDir" -> directory
                    "getPlayerName" -> "Synthetic test player"
                    "getLanguageCode" -> "en_us"
                    else -> when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Float.TYPE -> 0f
                        else -> null
                    }
                }
            } as Platform
            DangoMusic.start(platform, emptyList())
        }
    }
    private val sent = mutableListOf<JsonObject>()
    private val assembler = MusicProtocol.Assembler()
    private var network = ""
    private val transport = ServerMusic.Transport { bytes -> assembler.accept(bytes)?.let { sent.add(it) }; true }
    @Before fun reset() {
        ServerMusic.disconnected(); MusicPlayer.restoreQueue(emptyList(), -1, 0, false, false)
        network = UUID.randomUUID().toString(); sent.clear()
    }
    private fun deliver(type: String, body: JsonObject, rid: String = "") {
        body.addProperty("serverId", network)
        MusicProtocol.frames(MusicProtocol.message(type, rid, body)).forEach { ServerMusic.receive(it) }
    }
    private fun welcome(epoch: String = "first", confirmation: Boolean = false, history: Boolean = false,
                        catalog: Boolean = false, batch: Boolean = false, batchLimit: Int = 10) {
        ServerMusic.connectionOpened(); ServerMusic.playReady(transport)
        deliver("welcome", JsonObject().apply {
            addProperty("epoch", epoch); addProperty("channelName", "Test channel"); addProperty("playerId", "player")
            addProperty("canRequest", true); addProperty("canVote", true)
            addProperty("requestConfirmation", confirmation)
            addProperty("history", history)
            if (catalog) addProperty("catalog", true)
            if (batch) { addProperty("batchRequest", true); addProperty("batchLimit", batchLimit) }
        })
    }
    private fun join() {
        ServerMusic.join()
        val rid = sent.last { it.get("type").asString == "subscribe" }.get("requestId").asString
        deliver("result", JsonObject().apply { addProperty("ok", true); addProperty("message", "Joined server music") }, rid)
    }
    private fun historyPage(revision: Long, id: Long, page: Int = 0) = JsonObject().apply {
        addProperty("historyRevision", revision); addProperty("page", page); addProperty("total", 21)
        val track = MusicProtocol.Track(id, "Test $id", listOf("A"), 180000, "")
        add("entries", MusicProtocol.GSON.toJsonTree(listOf(MusicProtocol.HistoryItem(track, "A", 1000, false))))
    }
    @Test fun historyIsOnDemandAndReRequestUsesTheExistingQuoteFlow() {
        welcome(confirmation = true, history = true); join()
        deliver("snapshot", JsonObject().apply { addProperty("revision", 2); addProperty("historyRevision", 2) })
        assertTrue(ServerMusic.historyAvailable)
        assertFalse(sent.any { it.get("type").asString == "history" })
        sent.clear(); ServerMusic.refreshHistory(); ServerMusic.refreshHistory()
        val first = sent.single()
        assertTrue(ServerMusic.historyLoading); assertFalse(ServerMusic.historyCurrent)
        deliver("historyPage", historyPage(2, 42), first.get("requestId").asString)
        assertFalse(ServerMusic.historyLoading); assertTrue(ServerMusic.historyCurrent)
        ServerMusic.refreshHistory(); assertEquals(1, sent.size)
        ServerMusic.requestSong(ServerMusic.history.single().track)
        assertEquals("quoteRequest", sent.last().get("type").asString)
        assertEquals("42", sent.last().getAsJsonObject("body").get("nativeId").asString)
        assertNull(ServerMusic.pendingRequest)
        assertFalse(sent.any { it.get("type").asString == "confirmRequest" })
    }
    @Test fun historyRejectsOutOfOrderPagesAndOldConnections() {
        welcome(history = true)
        ServerMusic.requestHistory(0); val oldId = sent.last().get("requestId").asString
        ServerMusic.requestHistory(1); val newId = sent.last().get("requestId").asString
        deliver("historyPage", historyPage(8, 2, 1), newId)
        deliver("historyPage", historyPage(8, 3), oldId)
        assertEquals(1, ServerMusic.historyPage); assertEquals(2L, ServerMusic.history.single().track.id)
        deliver("snapshot", JsonObject().apply { addProperty("revision", 11); addProperty("historyRevision", 11) })
        ServerMusic.refreshHistory(); val stale = sent.last().get("requestId").asString
        deliver("historyPage", historyPage(10, 4), stale)
        assertFalse(ServerMusic.historyCurrent)
        assertEquals(2L, ServerMusic.history.single().track.id)
        ServerMusic.requestHistory(0); val transfer = sent.last().get("requestId").asString
        ServerMusic.configurationPhase(); welcome(history = true)
        deliver("historyPage", historyPage(12, 5), transfer)
        assertEquals(2L, ServerMusic.history.single().track.id)
        welcome(epoch = "restarted")
        assertFalse(ServerMusic.historyAvailable); assertTrue(ServerMusic.history.isEmpty())
        sent.clear(); ServerMusic.refreshHistory(); ServerMusic.requestHistory(0); assertTrue(sent.isEmpty())
    }
    @Test fun queueEstimateUsesPreviousPagesAndIgnoresOldPagesAndUnsupportedServers() {
        welcome()
        val track = MusicProtocol.Track(1, "Test", listOf("A"), 180000, "")
        val entry = MusicProtocol.Entry(track, "a", "A")
        fun page() = JsonObject().apply {
            addProperty("page", 1); addProperty("total", 22); addProperty("queueRevision", 4)
            add("entries", MusicProtocol.GSON.toJsonTree(listOf(entry, entry)))
        }
        val first = sent.last().get("requestId").asString
        deliver("queuePage", page(), first)
        assertNull(ServerMusic.queueWaitMs(0))
        deliver("snapshot", JsonObject().apply {
            addProperty("revision", 6); addProperty("queueRevision", 4); addProperty("paused", true)
            addProperty("ready", true); addProperty("positionMs", 12000); add("current", MusicProtocol.GSON.toJsonTree(entry))
        })
        ServerMusic.requestQueue(0); val late = sent.last().get("requestId").asString
        ServerMusic.requestQueue(1); val current = sent.last().get("requestId").asString
        deliver("queuePage", page().apply { addProperty("beforePageMs", 3600000) }, current)
        deliver("queuePage", page().apply { addProperty("beforePageMs", 0) }, late)
        assertTrue(ServerMusic.channelPaused); assertEquals(3768000L, ServerMusic.queueWaitMs(0))
        assertEquals(3948000L, ServerMusic.queueWaitMs(1)); assertNull(ServerMusic.queueWaitMs(2))
        deliver("snapshot", JsonObject().apply { addProperty("revision", 7); addProperty("queueRevision", 7) })
        assertNull(ServerMusic.queueWaitMs(0))
        ServerMusic.disconnected(); assertTrue(ServerMusic.queue.isEmpty()); assertEquals(0, ServerMusic.queuePage)
    }
    @Test fun queueRefreshUsesTheListRevisionAndFallsBackForOlderServers() {
        for (separateRevision in listOf(true, false)) {
            ServerMusic.disconnected()
            welcome()
            val request = sent.last { it.get("type").asString == "queue" }.get("requestId").asString
            fun state(revision: Long, queueVersion: Long) = JsonObject().apply {
                addProperty("revision", revision)
                if (separateRevision) addProperty("queueRevision", queueVersion)
            }
            deliver("queuePage", state(10, 4).apply { add("entries", com.google.gson.JsonArray()) }, request)
            sent.clear()
            deliver("snapshot", state(11, 4).apply { addProperty("listeners", 7); addProperty("votes", 1) })
            assertEquals(7, ServerMusic.listeners)
            assertEquals(1, ServerMusic.votes)
            assertEquals(if (separateRevision) 0 else 1, sent.count { it.get("type").asString == "queue" })
            deliver("snapshot", state(12, 12))
            assertEquals(1, sent.count { it.get("type").asString == "queue" })
        }
    }
    @Test fun serverChannelLocksSpeedButKeepsPitchAndEqualizer() {
        val key = "netease:sync-tuning-fixture"
        val saved = SoundTuning.get(null)
        SoundTuning.setRemembered(key, true)
        try {
            SoundTuning.update(key, SoundTuning.Setting(speed = 2f, semitones = 12f, eqOn = true, eq = FloatArray(10) { 3f }))
            assertEquals(2f, SoundTuning.effective(key).speed, 0f)
            welcome(); join()
            val effective = SoundTuning.effective(key)
            assertEquals(1f, effective.speed, 0f)
            assertEquals(2f, effective.pitch, 0.001f)
            assertArrayEquals(FloatArray(10) { 3f }, effective.eq, 0f)
            SoundTuning.update(key, SoundTuning.get(key).with(linked = true))
            assertEquals(1f, SoundTuning.effective(key).pitch, 0f)
            ServerMusic.leave()
            assertEquals(2f, SoundTuning.effective(key).speed, 0f)
        } finally {
            ServerMusic.disconnected()
            SoundTuning.setRemembered(key, false)
            SoundTuning.update(null, saved)
        }
    }
    @Test fun externalPlayerNeverTakesOverEmptyServerChannelOrParty() {
        val field = SystemMedia::class.java.getDeclaredField("track").apply { isAccessible = true }
        val previous = field.get(null)
        val external = NeteaseTrack(91, "Other app", listOf("Fixture"), 120000, "")
        try {
            field.set(null, external)
            assertTrue(MusicPlayer.external)
            assertSame(external, MusicPlayer.shownTrack)
            welcome(); join()
            assertFalse(MusicPlayer.external)
            assertFalse(MusicPlayer.shownActive)
            assertNull(MusicPlayer.shownTrack)
            ServerMusic.leave()
            assertTrue(MusicPlayer.external)
            val role = ListenParty::class.java.getDeclaredField("role").apply { isAccessible = true }
            val oldRole = role.get(null)
            try {
                role.set(null, ListenParty.Role.MEMBER)
                assertFalse(MusicPlayer.external)
                assertTrue(SoundTuning.speedLocked)
            } finally { role.set(null, oldRole) }
        } finally {
            ServerMusic.disconnected()
            field.set(null, previous)
        }
    }
    @Test fun standaloneListenTogetherCannotStartOutsideServerChannel() {
        assertFalse(ServerMusic.joined)
        ListenParty.create()
        ListenParty.join("D-TEST1")
        ListenParty.probeServer()
        assertEquals(ListenParty.Role.NONE, ListenParty.role)
        assertFalse(ListenParty.busy)
        assertEquals("", ListenParty.code)
        assertFalse(Thread.getAllStackTraces().keys.any { it.name == "Dango-PartyTick" })
    }
    @Test fun firstVisitDoesNotAutoJoin() { welcome(); assertTrue(ServerMusic.available); assertFalse(ServerMusic.joined); assertFalse(sent.any { it.get("type").asString == "subscribe" }) }
    private fun multiSourceWelcome() {
        deliver("welcome", JsonObject().apply {
            addProperty("epoch", "first"); addProperty("canRequest", true); addProperty("admin", true)
            addProperty("requestConfirmation", true)
            add("sources", com.google.gson.JsonArray().apply { add(com.google.gson.JsonPrimitive("netease")); add(com.google.gson.JsonPrimitive("qq")) })
        })
    }
    @Test fun channelSourcePreferenceSurvivesTransferAndIsSeparateFromPersonalSource() {
        welcome(); multiSourceWelcome()
        MusicSources.selected = MusicSource.KUGOU
        ServerMusic.selectSearchSource(MusicSource.QQ); ServerMusic.search("Synthetic song")
        assertEquals("qq", sent.last().getAsJsonObject("body").get("source").asString)
        ServerMusic.configurationPhase(); ServerMusic.playReady(transport); multiSourceWelcome()
        assertEquals(MusicSource.QQ, ServerMusic.searchSource)
        assertEquals(MusicSource.KUGOU, MusicSources.selected)
        ServerMusic.disconnected(); network = UUID.randomUUID().toString(); welcome(); multiSourceWelcome()
        assertEquals(MusicSource.NETEASE, ServerMusic.searchSource)
        MusicSources.selected = MusicSource.NETEASE
    }
    @Test fun qqRequestUsesNativeMidAndSourcesNotOfferedByServerRemainPersonalOnly() {
        welcome(); multiSourceWelcome(); join(); sent.clear()
        val qq = NeteaseTrack(-123, "Synthetic QQ", listOf("Fixture"), 180000, "", MusicSource.QQ, "001FixtureMID")
        val kugou = NeteaseTrack(-456, "Synthetic Kugou", listOf("Fixture"), 180000, "", MusicSource.KUGOU, "SyntheticHash")
        assertFalse(ServerMusic.canRequestTrack(kugou)); assertTrue(ServerMusic.canRequestTrack(qq))
        ServerMusic.requestSong(qq)
        val request = sent.single().getAsJsonObject("body")
        assertEquals("qq", request.get("source").asString); assertEquals("001FixtureMID", request.get("nativeId").asString)
    }
    @Test fun serverQrSurvivesConfigurationAndClosesOnRealDisconnect() {
        welcome(); multiSourceWelcome()
        deliver("serverLogin", JsonObject().apply {
            addProperty("sessionId", "fixture-qr"); addProperty("source", "qq"); addProperty("state", "waiting")
            addProperty("image", ""); addProperty("expiresInMs", 180000)
        })
        val login = ServerMusic.serverLogin; assertNotNull(login)
        ServerMusic.configurationPhase(); ServerMusic.playReady(transport); multiSourceWelcome()
        assertSame(login, ServerMusic.serverLogin)
        ServerMusic.disconnected(); assertNull(ServerMusic.serverLogin)
    }
    @Test fun helloAdvertisesChatJoinOnConnectionAndBackendTransfer() {
        welcome(); ServerMusic.configurationPhase(); ServerMusic.playReady(transport)
        val hellos = sent.filter { it.get("type").asString == "hello" }
        assertEquals(2, hellos.size); assertTrue(hellos.all { it.getAsJsonObject("body").get("chatJoin").asBoolean })
    }
    @Test fun openMenuIsOneShotAndCannotSurviveBackendChanges() {
        welcome()
        assertTrue(sent.first().getAsJsonObject("body")["openMenu"].asBoolean)
        sent.clear()
        fun request(epoch: String) = deliver("openMenu", JsonObject().apply { addProperty("epoch", epoch) })
        request("old")
        assertFalse(ServerMusic.consumeMenuRequest())
        repeat(2) { request("first") }
        assertTrue(ServerMusic.consumeMenuRequest())
        assertFalse(ServerMusic.consumeMenuRequest())
        assertTrue(sent.isEmpty())
        assertFalse(ServerMusic.joined)
        request("first")
        ServerMusic.configurationPhase()
        request("first")
        assertFalse(ServerMusic.consumeMenuRequest())
        welcome("new")
        request("new")
        ServerMusic.disconnected()
        assertFalse(ServerMusic.consumeMenuRequest())
    }
    @Test fun chatJoinUsesNormalSubscriptionAndRestoresPersonalPlaybackOnLeave() {
        val track = NeteaseTrack(101, "Synthetic personal track", listOf("Fixture artist"), 180000, "")
        MusicPlayer.restoreQueue(listOf(track), 0, 0, false, false)
        welcome(); sent.clear()
        repeat(2) { deliver("joinChannel", JsonObject().apply { addProperty("epoch", "first") }) }
        assertEquals("subscribe", sent.single().get("type").asString)
        assertFalse(ServerMusic.joined)
        deliver("result", JsonObject().apply { addProperty("ok", true) }, sent.single().get("requestId").asString)
        assertTrue(ServerMusic.joined); assertTrue(MusicPlayer.followMode)
        ServerMusic.togglePause(); sent.clear()
        deliver("joinChannel", JsonObject().apply { addProperty("epoch", "first") })
        assertTrue(sent.isEmpty()); assertTrue(ServerMusic.locallyPaused)
        ServerMusic.leave()
        assertFalse(ServerMusic.joined); assertFalse(MusicPlayer.followMode)
        assertEquals(101, MusicPlayer.queue.single().id); assertFalse(MusicPlayer.active)
    }
    @Test fun chatJoinIgnoresOldServerEpochAndConfigurationPhase() {
        welcome("restarted"); sent.clear()
        deliver("joinChannel", JsonObject().apply { addProperty("epoch", "first") })
        deliver("joinChannel", JsonObject())
        assertTrue(sent.isEmpty()); assertFalse(ServerMusic.joined)
        ServerMusic.configurationPhase()
        deliver("joinChannel", JsonObject().apply { addProperty("epoch", "restarted") })
        assertTrue(sent.isEmpty()); assertFalse(ServerMusic.joined)
    }
    @Test fun chatJoinRemembersTheChoiceAfterSuccessfulSubscription() {
        welcome(); sent.clear()
        deliver("joinChannel", JsonObject().apply { addProperty("epoch", "first") })
        deliver("result", JsonObject().apply { addProperty("ok", true) }, sent.single().get("requestId").asString)
        ServerMusic.disconnected(); sent.clear(); welcome()
        assertTrue(sent.any { it.get("type").asString == "subscribe" })
    }
    @Test fun leavingRestoresAnInactivePersonalQueue() {
        val track = NeteaseTrack(101, "Synthetic personal track", listOf("Fixture artist"), 180000, "")
        MusicPlayer.restoreQueue(listOf(track), 0, 0, false, false)
        welcome(); join(); assertTrue(ServerMusic.joined)
        ServerMusic.leave(); assertFalse(ServerMusic.joined); assertEquals(101, MusicPlayer.queue.single().id); assertFalse(MusicPlayer.active)
    }
    private fun withMusicLoaderBlocked(action: () -> Unit) {
        val loader = MusicPlayer::class.java.getDeclaredField("loader").apply { isAccessible = true }.get(null) as ExecutorService
        val ready = CountDownLatch(1); val release = CountDownLatch(1)
        val blocked = loader.submit { ready.countDown(); check(release.await(30, TimeUnit.SECONDS)) }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            action()
        } finally {
            ServerMusic.disconnected(); MusicPlayer.stop()
            release.countDown(); blocked.get(5, TimeUnit.SECONDS)
            loader.submit {}.get(5, TimeUnit.SECONDS)
        }
    }
    private fun syntheticPersonalPlayback(state: MusicPlayer.State) {
        val tracks = listOf(101L, 102L).map { NeteaseTrack(it, "Synthetic personal track $it", listOf("Fixture artist"), 180000, "") }
        MusicPlayer.restoreQueue(tracks, 1, 42000, true, state != MusicPlayer.State.STOPPED)
        // Simulate playback without network requests or a real audio device.
        MusicPlayer::class.java.getDeclaredField("state").apply { isAccessible = true }.set(null, state)
        MusicPlayer::class.java.getDeclaredField("seekBaseMs").apply { isAccessible = true }.setLong(null, 42000)
    }
    @Test fun serverPlaybackRejectsPersonalQualityReloadAndClearsItsOverride() = withMusicLoaderBlocked {
        welcome(); syntheticPersonalPlayback(MusicPlayer.State.PAUSED)
        PlaybackQuality.override = AudioQuality.LOSSLESS
        join()
        val track = NeteaseTrack(999, "Server track", emptyList(), 180000, "")
        MusicPlayer.playServerTrack(track, "https://fixture.invalid/server.mp3", { 10000L }, { false })
        assertNull(PlaybackQuality.override)
        val generation = MusicPlayer::class.java.getDeclaredField("generation").apply { isAccessible = true }
        val before = generation.getInt(null)
        MusicPlayer.reloadWithQuality(AudioQuality.LOSSLESS)
        assertEquals(before, generation.getInt(null))
        assertSame(track, MusicPlayer.current)
        assertNull(PlaybackQuality.override)
        ServerMusic.disconnected()
        assertEquals(MusicPlayer.State.PAUSED, MusicPlayer.state)
        assertEquals(42000L, MusicPlayer.positionMs)
        assertNull(PlaybackQuality.override)
    }
    @Test fun temporaryQualityClearsOnTrackChangeAndStop() = withMusicLoaderBlocked {
        syntheticPersonalPlayback(MusicPlayer.State.PAUSED)
        val queue = MusicPlayer.queue
        PlaybackQuality.override = AudioQuality.LOSSLESS
        MusicPlayer.restoreQueue(queue, 1, 42000, true)
        assertEquals(AudioQuality.LOSSLESS, PlaybackQuality.override)
        MusicPlayer.restoreQueue(queue, 0, 0, true)
        assertNull(PlaybackQuality.override)
        PlaybackQuality.override = AudioQuality.LOSSLESS
        MusicPlayer.playIndex(1)
        assertNull(PlaybackQuality.override)
        PlaybackQuality.override = AudioQuality.STANDARD
        MusicPlayer.stop()
        assertNull(PlaybackQuality.override)
        assertEquals("", MusicPlayer.playingQuality)
    }
    @Test fun disconnectPausesServerListenersButPreservesPersonalPlaybackState() = withMusicLoaderBlocked {
        for (initial in listOf(MusicPlayer.State.PLAYING, MusicPlayer.State.PAUSED, MusicPlayer.State.LOADING, MusicPlayer.State.STOPPED)) {
            for (serverChannel in listOf(false, true)) {
                network = UUID.randomUUID().toString(); welcome(); syntheticPersonalPlayback(initial)
                val queue = MusicPlayer.queue; val track = MusicPlayer.current; val position = MusicPlayer.positionMs
                if (serverChannel) join()
                ServerMusic.disconnected()
                val expected = if (serverChannel && initial != MusicPlayer.State.STOPPED) MusicPlayer.State.PAUSED else initial
                repeat(2) {
                    assertFalse(ServerMusic.joined); assertFalse(ServerMusic.available); assertFalse(MusicPlayer.followMode)
                    assertEquals(expected, MusicPlayer.state); assertEquals(queue, MusicPlayer.queue)
                    assertEquals(track, MusicPlayer.current); assertEquals(1, MusicPlayer.index); assertEquals(position, MusicPlayer.positionMs)
                    ServerMusic.disconnected()
                }
            }
        }
    }
    @Test fun manualLeaveAndExplicitPlayStillResumePersonalPlayback() = withMusicLoaderBlocked {
        for (disconnect in listOf(false, true)) {
            network = UUID.randomUUID().toString(); welcome(); syntheticPersonalPlayback(MusicPlayer.State.PLAYING); join()
            if (disconnect) {
                ServerMusic.disconnected()
                assertEquals(MusicPlayer.State.PAUSED, MusicPlayer.state); assertEquals(42000L, MusicPlayer.positionMs)
                MusicPlayer.seek(45000)
                assertEquals(MusicPlayer.State.PAUSED, MusicPlayer.state); assertEquals(45000L, MusicPlayer.positionMs)
                MusicPlayer.togglePause()
            } else ServerMusic.leave()
            assertFalse(ServerMusic.joined); assertFalse(MusicPlayer.followMode)
            assertEquals(MusicPlayer.State.LOADING, MusicPlayer.state); assertEquals(102L, MusicPlayer.current?.id)
            MusicPlayer.stop()
        }
    }
    @Test fun backendConfigurationAndRehandshakeKeepSubscription() {
        welcome(); join(); ServerMusic.configurationPhase()
        assertTrue(ServerMusic.joined)
        welcome(); assertTrue(ServerMusic.joined)
        ServerMusic.disconnected(); assertFalse(ServerMusic.joined); assertFalse(ServerMusic.available)
    }
    @Test fun serverChannelDetachesListenTogetherAndIgnoresItsOldPlaybackRequests() = withMusicLoaderBlocked {
        welcome(); syntheticPersonalPlayback(MusicPlayer.State.PAUSED)
        synchronized(MusicPlayer) {
            ListenParty::class.java.getDeclaredField("role").apply { isAccessible = true }.set(null, ListenParty.Role.MEMBER)
            ListenParty::class.java.getDeclaredField("memberControl").apply { isAccessible = true }.set(null, false)
            MusicPlayer.followMode = true
            assertTrue(ListenParty.controlsLocked)
            join()
            assertEquals(ListenParty.Role.NONE, ListenParty.role)
            assertFalse(ListenParty.controlsLocked)
            assertFalse(ListenParty.canControl)
            ListenParty.create(); ListenParty.join("D-TEST1")
            assertEquals("Leave Server Music before joining Listen Together.", ListenParty.status)
            assertFalse(ListenParty.busy)
            val track = NeteaseTrack(999, "Old room song", emptyList(), 180000, "")
            val request = PartyRequest("old", "fixture", "Fixture", PartyRequest.PLAY, 0, System.currentTimeMillis(), track)
            ListenParty::class.java.getDeclaredMethod("runRequest", PartyRequest::class.java).apply { isAccessible = true }.invoke(ListenParty, request)
            ListenParty::class.java.getDeclaredMethod("followTick").apply { isAccessible = true }.invoke(ListenParty)
            assertTrue(MusicPlayer.followMode)
            assertNotEquals(999L, MusicPlayer.current?.id)
            ServerMusic.disconnected()
            assertEquals(MusicPlayer.State.PAUSED, MusicPlayer.state)
            MusicPlayer.seek(45000)
            assertEquals(45000L, MusicPlayer.positionMs)
            MusicPlayer.togglePause()
            assertEquals(MusicPlayer.State.LOADING, MusicPlayer.state)
        }
    }
    @Test fun oldFmResponseCannotChangeServerPlaybackOrPausedRestoredQueue() = withMusicLoaderBlocked {
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        val track = NeteaseTrack(101, "Synthetic FM", emptyList(), 180000, "")
        val extra = NeteaseTrack(102, "Stale FM result", emptyList(), 180000, "")
        val radio: () -> List<NeteaseTrack> = {
            started.countDown(); check(release.await(10, TimeUnit.SECONDS)); listOf(extra)
        }
        val worker = MusicPlayer::class.java.getDeclaredField("radioWorker").apply { isAccessible = true }.get(null) as ExecutorService
        try {
            MusicPlayer.playQueue(listOf(track), 0, radio)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            welcome(); join(); assertNull(MusicPlayer.radio)
            MusicPlayer.playServerTrack(extra, "https://fixture.invalid/song.mp3", { 0L }, { false })
            assertNull(MusicPlayer.radio)
            ServerMusic.disconnected()
            assertEquals(MusicPlayer.State.PAUSED, MusicPlayer.state); assertSame(radio, MusicPlayer.radio)
            release.countDown(); worker.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(track), MusicPlayer.queue); assertEquals(MusicPlayer.State.PAUSED, MusicPlayer.state)
            MusicPlayer.togglePause()
            assertSame(radio, MusicPlayer.radio); assertEquals(MusicPlayer.State.LOADING, MusicPlayer.state)
        } finally { release.countDown(); worker.submit {}.get(5, TimeUnit.SECONDS) }
    }
    @Test fun fmAppendsUniqueTracksAndStopsFetchingWhenStopped() = withMusicLoaderBlocked {
        val track = NeteaseTrack(101, "Synthetic FM", emptyList(), 180000, "")
        val extra = NeteaseTrack(102, "Next FM track", emptyList(), 180000, "")
        MusicPlayer.playQueue(listOf(track), 0) { listOf(track, extra, extra) }
        val worker = MusicPlayer::class.java.getDeclaredField("radioWorker").apply { isAccessible = true }.get(null) as ExecutorService
        worker.submit {}.get(5, TimeUnit.SECONDS)
        assertEquals(listOf(track, extra), MusicPlayer.queue)
        MusicPlayer.stop(); assertNull(MusicPlayer.radio)
    }
    @Test fun partialPlaylistCanGrowWithoutRestartingOrReplacingAnotherQueue() {
        val tracks = listOf(101L, 102L).map { NeteaseTrack(it, "Fixture $it", emptyList(), 180000, "") }
        val partial = listOf(tracks.first())
        MusicPlayer.restoreQueue(partial, 0, 42000, true)
        MusicPlayer.growQueue(partial, tracks)
        assertSame(tracks, MusicPlayer.queue); assertEquals(42000L, MusicPlayer.positionMs)
        assertEquals(MusicPlayer.State.PAUSED, MusicPlayer.state)
        MusicPlayer.growQueue(partial, tracks + tracks.first())
        MusicPlayer.growQueue(tracks, listOf(tracks.last()) + tracks)
        assertSame(tracks, MusicPlayer.queue)
    }
    @Test fun personalSelectionRequiresConfirmation() {
        welcome(); join()
        ServerMusic.playPersonal(emptyList(), 0)
        assertTrue(ServerMusic.joined); assertNotNull(ServerMusic.pendingPersonal)
        ServerMusic.cancelPersonal(); assertTrue(ServerMusic.joined); assertNull(ServerMusic.pendingPersonal)
    }
    @Test fun pauseIsLocalAndNextSendsVote() {
        welcome(); join()
        deliver("snapshot", JsonObject().apply { addProperty("revision", 1); addProperty("instance", "fixture-current-song") })
        sent.clear()
        ServerMusic.togglePause(); assertTrue(ServerMusic.locallyPaused); assertTrue(sent.isEmpty())
        ServerMusic.previous(); ServerMusic.seek(5000); assertTrue(sent.isEmpty())
        ServerMusic.next(); assertEquals("vote", sent.single().get("type").asString)
        assertEquals("fixture-current-song", sent.single().getAsJsonObject("body").get("instance").asString)
    }
    @Test fun personalQueueMenuCannotStartPlaybackWhileListeningToTheChannel() {
        welcome(); join()
        val track = NeteaseTrack(101, "Fixture", emptyList(), 60000, "")
        val queue = MusicPlayer.queue
        assertFalse(MusicPlayer.canEditQueue)
        assertEquals(MusicPlayer.QueueAdd.REFUSED, MusicPlayer.insertNext(track))
        assertEquals(MusicPlayer.QueueAdd.REFUSED, MusicPlayer.enqueue(track))
        assertSame(queue, MusicPlayer.queue)
        assertTrue(ServerMusic.joined)
    }
    @Test fun serverAudioDownloadFetchesCdnThroughTheValidatedTransport() {
        val requests = AtomicInteger()
        val internalHits = AtomicInteger()
        val downloaded = CountDownLatch(1)
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/audio") { exchange ->
                requests.incrementAndGet()
                val bytes = ByteArray(12_000)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                downloaded.countDown()
            }
            createContext("/redirect") { exchange ->
                exchange.responseHeaders.add("Location", "http://127.0.0.1:${address.port}/internal")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/internal") { exchange ->
                internalHits.incrementAndGet()
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            start()
        }
        val url = "http://m10.music.126.net/audio"
        try {
            val download = CompletableFuture.supplyAsync {
                ServerAudioDownload.read(url, { true }, { host ->
                    arrayOf(InetAddress.getByName(if (host == "music.163.com") "198.18.0.57" else "198.18.0.131"))
                }) { address ->
                    assertEquals("https", address.protocol)
                    assertEquals("m10.music.126.net", address.host)
                    URL("http://127.0.0.1:${http.address.port}${address.path}").openConnection() as HttpURLConnection
                }
            }
            assertNotNull(download.get(5, TimeUnit.SECONDS))
            assertTrue(downloaded.await(5, TimeUnit.SECONDS))
            assertEquals(1, requests.get())
            val redirected = ServerAudioDownload.read("https://m10.music.126.net/redirect", { true },
                { arrayOf(InetAddress.getByName("8.8.8.8")) }) { address ->
                URL("http://127.0.0.1:${http.address.port}${address.path}").openConnection() as HttpURLConnection
            }
            assertNull(redirected)
            assertEquals(0, internalHits.get())
        } finally {
            ServerMusic.disconnected()
            http.stop(0)
        }
    }
    @Test fun snapshotsIgnoreOlderRevisionAndRestartResetsIt() {
        welcome()
        deliver("snapshot", JsonObject().apply { addProperty("revision", 10); addProperty("listeners", 4) })
        deliver("snapshot", JsonObject().apply { addProperty("revision", 9); addProperty("listeners", 2) })
        assertEquals(4, ServerMusic.listeners)
        welcome("restarted")
        deliver("snapshot", JsonObject().apply { addProperty("revision", 0); addProperty("listeners", 1) })
        assertEquals(1, ServerMusic.listeners)
    }
    @Test fun subscriptionPreferenceBelongsToNetworkId() {
        welcome(); join()
        ServerMusic.disconnected(); sent.clear(); welcome()
        assertTrue(sent.any { it.get("type").asString == "subscribe" })
        ServerMusic.disconnected(); network = UUID.randomUUID().toString(); sent.clear(); welcome()
        assertFalse(sent.any { it.get("type").asString == "subscribe" })
    }
    @Test fun serverPauseFreezesPositionAndDisconnectClearsClock() {
        welcome()
        val track = MusicProtocol.Track(101, "Synthetic clock song", listOf("Fixture"), 180000, "")
        deliver("snapshot", JsonObject().apply {
            addProperty("revision", 1); addProperty("instance", "clock")
            add("current", MusicProtocol.GSON.toJsonTree(MusicProtocol.Entry(track, "a", "A")))
            addProperty("positionMs", 5000); addProperty("paused", true); addProperty("ready", true)
        })
        assertEquals(5000L, ServerMusic.expectedPosition())
        assertEquals(5000L, CompletableFuture.supplyAsync { ServerMusic.expectedPosition() }.get())
        ServerMusic.disconnected(); assertEquals(0L, ServerMusic.expectedPosition())
    }
    private fun quote(expires: Long = 60000) {
        val rid = sent.last { it.get("type").asString == "quoteRequest" }.get("requestId").asString
        deliver("requestQuote", JsonObject().apply {
            addProperty("quoteId", "synthetic-quote"); addProperty("songId", 101)
            addProperty("amount", "12.5"); addProperty("currencyName", "KU\u5e01"); addProperty("expiresInMs", expires)
        }, rid)
    }
    @Test fun paidRequestShowsServerPriceAndWaitsForConfirmation() {
        welcome(confirmation = true); join(); sent.clear()
        ServerMusic.requestSong(101, "Synthetic selection")
        assertEquals("quoteRequest", sent.single().get("type").asString)
        quote()
        assertEquals("12.5", ServerMusic.pendingRequest?.amount)
        assertEquals("KU\u5e01", ServerMusic.pendingRequest?.currency)
        assertEquals("Synthetic selection", ServerMusic.pendingRequest?.songName)
        sent.clear(); ServerMusic.confirmSongRequest(); ServerMusic.confirmSongRequest()
        assertEquals("confirmRequest", sent.single().get("type").asString)
        assertEquals("synthetic-quote", sent.single().getAsJsonObject("body").get("quoteId").asString)
        assertFalse(sent.single().getAsJsonObject("body").has("amount")); assertNull(ServerMusic.pendingRequest)
    }
    @Test fun cancellingTheDialogSendsNoConfirmedRequest() {
        welcome(confirmation = true); join(); ServerMusic.requestSong(101); quote(); sent.clear()
        ServerMusic.cancelSongRequest()
        assertEquals("cancelRequest", sent.single().get("type").asString); assertNull(ServerMusic.pendingRequest)
    }
    @Test fun freeLegacyServerAlsoGetsALocalConfirmation() {
        welcome(); join(); sent.clear(); ServerMusic.requestSong(101)
        assertTrue(sent.isEmpty()); assertEquals("0", ServerMusic.pendingRequest?.amount)
        ServerMusic.confirmSongRequest(); assertEquals("request", sent.single().get("type").asString)
    }
    @Test fun backendTransferKeepsTheQuoteButDisconnectDropsIt() {
        welcome(confirmation = true); join(); ServerMusic.requestSong(101); quote()
        val original = ServerMusic.pendingRequest
        ServerMusic.configurationPhase(); welcome(confirmation = true)
        assertSame(original, ServerMusic.pendingRequest)
        ServerMusic.disconnected(); assertNull(ServerMusic.pendingRequest)
    }
    @Test fun expiredQuoteClosesWithoutSendingConfirmation() {
        welcome(confirmation = true); join(); ServerMusic.requestSong(101); quote(0); sent.clear()
        ServerMusic.confirmSongRequest()
        assertTrue(sent.isEmpty()); assertNull(ServerMusic.pendingRequest)
    }
    @Test fun pendingPaymentStaysActiveUntilTheFinalReceipt() {
        welcome(confirmation = true); join(); ServerMusic.requestSong(101); quote(); ServerMusic.confirmSongRequest()
        val rid = sent.last { it.get("type").asString == "confirmRequest" }.get("requestId").asString
        deliver("result", JsonObject().apply { addProperty("ok", false); addProperty("pending", true); addProperty("message", "Synthetic pending receipt") }, rid)
        assertTrue(ServerMusic.requestingSong); assertEquals("Synthetic pending receipt", ServerMusic.requestFeedback)
        deliver("result", JsonObject().apply { addProperty("ok", true); addProperty("message", "Synthetic completed receipt") }, rid)
        assertFalse(ServerMusic.requestingSong); assertEquals("Synthetic completed receipt", ServerMusic.requestFeedback)
    }
    @Test fun pendingPaymentSurvivesTheOrdinaryRequestTimeoutAndLateReceipt() {
        welcome(confirmation = true); join(); ServerMusic.requestSong(101); quote(); ServerMusic.confirmSongRequest()
        val rid = sent.last { it.get("type").asString == "confirmRequest" }.get("requestId").asString
        deliver("result", JsonObject().apply { addProperty("pending", true); addProperty("message", "Checking") }, rid)
        @Suppress("UNCHECKED_CAST")
        val pending = ServerMusic::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(null) as MutableMap<String, Pair<String, Long>>
        pending[rid] = "confirmRequest" to (System.nanoTime() - 61_000_000_000L)
        ServerMusic.tick()
        assertTrue(ServerMusic.requestingSong)
        assertEquals("Checking", ServerMusic.requestFeedback)
        deliver("result", JsonObject().apply { addProperty("ok", true); addProperty("message", "Paid") }, rid)
        assertFalse(ServerMusic.requestingSong)
        assertEquals("Paid", ServerMusic.requestFeedback)
    }
    @Test fun reconnectRecoversPaymentStatusAndCompactPacketsRetainAccountInfo() {
        welcome(confirmation = true)
        deliver("welcome", JsonObject().apply {
            addProperty("epoch", "first"); addProperty("accountSharing", true); addProperty("compactSnapshots", true)
            add("payment", JsonObject().apply {
                addProperty("requestId", "receipt"); addProperty("pending", true); addProperty("message", "Checking")
            })
        })
        assertTrue(ServerMusic.requestingSong)
        deliver("snapshot", JsonObject().apply {
            addProperty("revision", 1)
            add("accounts", com.google.gson.JsonArray().apply { add(JsonObject().apply { addProperty("source", "qq") }) })
        })
        deliver("snapshot", JsonObject().apply { addProperty("revision", 2) })
        assertEquals("qq", ServerMusic.accounts.single().source)
        deliver("result", JsonObject().apply { addProperty("ok", true); addProperty("message", "Paid") }, "receipt")
        assertFalse(ServerMusic.requestingSong)
        assertEquals("Paid", ServerMusic.requestFeedback)
    }
    @Test fun searchDuringTransferCannotLeaveASpinnerWithoutARequest() {
        welcome(); join(); ServerMusic.configurationPhase()
        ServerMusic.search("fixture")
        assertFalse(ServerMusic.searching)
        assertTrue(sent.none { it.get("type").asString == "search" })
        assertTrue(ServerMusic.status.contains("searching"))
    }
    @Test fun unrelatedPendingResultCannotReplaceAPaymentOrReviveASettledOne() {
        welcome(confirmation = true); join(); ServerMusic.requestSong(101); quote(); ServerMusic.confirmSongRequest()
        val rid = sent.last { it.get("type").asString == "confirmRequest" }.get("requestId").asString
        val waiting = JsonObject().apply { addProperty("pending", true); addProperty("message", "Checking") }
        deliver("result", waiting, rid)
        deliver("result", JsonObject().apply { addProperty("pending", true); addProperty("message", "Other") }, "other")
        assertEquals("Checking", ServerMusic.requestFeedback)
        deliver("result", JsonObject().apply { addProperty("ok", true); addProperty("message", "Paid") }, rid)
        deliver("result", waiting, rid)
        assertFalse(ServerMusic.requestingSong)
        assertEquals("Paid", ServerMusic.requestFeedback)
    }
    @Test fun ordinaryPlayersReceiveOnlyTheirSharedLoginAndAccountStateSurvivesBackendTransfer() {
        welcome()
        val info = JsonObject().apply { addProperty("epoch", "first"); addProperty("accountSharing", true); addProperty("admin", false) }
        deliver("welcome", info)
        val login = JsonObject().apply {
            addProperty("sessionId", "shared-fixture"); addProperty("source", "qq"); addProperty("state", "waiting"); addProperty("expiresInMs", 180000)
        }
        deliver("serverLogin", login); assertNull(ServerMusic.serverLogin)
        login.addProperty("shared", true); deliver("serverLogin", login); assertTrue(ServerMusic.serverLogin!!.shared)
        val row = JsonObject().apply {
            addProperty("source", "qq"); addProperty("generation", "fixture-generation"); addProperty("state", "valid")
            addProperty("contributorName", "Fixture"); addProperty("ownContribution", true); addProperty("free", true)
        }
        deliver("snapshot", JsonObject().apply { add("accounts", com.google.gson.JsonArray().apply { add(row) }) })
        assertTrue(ServerMusic.accounts.single().free)
        ServerMusic.configurationPhase(); ServerMusic.playReady(transport); deliver("welcome", info)
        assertEquals("fixture-generation", ServerMusic.accounts.single().generation)
        ServerMusic.disconnected(); assertTrue(ServerMusic.accounts.isEmpty()); assertNull(ServerMusic.serverLogin); assertFalse(ServerMusic.accountSharing)
    }
    @Test fun changedPriceRequiresAnotherExplicitConfirmationAndShowsContributionDiscount() {
        welcome(confirmation = true); join(); ServerMusic.requestSong(101, "Fixture song"); quote(); ServerMusic.confirmSongRequest()
        val rid = sent.last { it.get("type").asString == "confirmRequest" }.get("requestId").asString
        val count = sent.size
        deliver("requestQuote", JsonObject().apply {
            addProperty("quoteId", "replacement-quote"); addProperty("songId", 101); addProperty("amount", "0")
            addProperty("expiresInMs", 60000); addProperty("updated", true); addProperty("discountReason", "contribution")
        }, rid)
        assertEquals(count, sent.size); assertFalse(ServerMusic.requestingSong)
        assertEquals("Fixture song", ServerMusic.pendingRequest!!.songName); assertTrue(ServerMusic.pendingRequest!!.contribution); assertTrue(ServerMusic.pendingRequest!!.updated)
        ServerMusic.confirmSongRequest(); assertEquals("replacement-quote", sent.last().getAsJsonObject("body").get("quoteId").asString)
    }


    @Test fun catalogPlaylistAndBatchFlowWorksAndOldServersStaySearchOnly() {
        val previous = me.sorihiko.dango.i18n.I18n.language
        me.sorihiko.dango.i18n.I18n.language = me.sorihiko.dango.i18n.I18n.ENGLISH
        try {
            welcome(catalog = true, batch = true, batchLimit = 7); join()
            assertTrue(ServerMusic.catalogAvailable); assertTrue(ServerMusic.batchRequestAvailable); assertEquals(7, ServerMusic.batchLimit)
            sent.clear()
            ServerMusic.refreshCatalog("charts")
            val catalogRequest = sent.last()
            assertEquals("catalog", catalogRequest.get("type").asString)
            val catalogBody = catalogRequest.getAsJsonObject("body")
            assertEquals("netease", catalogBody.get("source").asString); assertEquals("charts", catalogBody.get("kind").asString)
            assertTrue(ServerMusic.catalogLoading)
            deliver("catalogResults", JsonObject().apply {
                addProperty("source", "netease"); addProperty("kind", "charts"); addProperty("page", 0); addProperty("hasNext", false)
                add("items", MusicProtocol.GSON.toJsonTree(listOf(mapOf("id" to "101", "name" to "Chart", "coverUrl" to "", "trackCount" to 3, "group" to "Group"))))
            }, catalogRequest.get("requestId").asString)
            assertFalse(ServerMusic.catalogLoading); assertEquals(1, ServerMusic.catalogItems.size)
            assertEquals("Chart", ServerMusic.catalogItems.single().name); assertEquals("Group", ServerMusic.catalogItems.single().group)
            sent.clear(); ServerMusic.ensureCatalog("charts"); assertTrue(sent.isEmpty())

            ServerMusic.openPlaylist("charts", "101")
            val playlistRequest = sent.last()
            assertEquals("playlist", playlistRequest.get("type").asString)
            assertEquals("101", playlistRequest.getAsJsonObject("body").get("id").asString)
            assertTrue(ServerMusic.playlistLoading); assertNull(ServerMusic.playlistView)
            deliver("playlistTracks", JsonObject().apply {
                addProperty("source", "netease"); addProperty("kind", "charts"); addProperty("id", "101")
                addProperty("name", "Chart"); addProperty("coverUrl", ""); addProperty("trackCount", 2)
                addProperty("page", 0); addProperty("hasNext", false)
                add("tracks", MusicProtocol.GSON.toJsonTree(listOf(
                    MusicProtocol.Track(101, "One", listOf("A"), 180000, "").apply { source = "netease"; nativeId = "101" },
                    MusicProtocol.Track(102, "Two", listOf("B"), 180000, "").apply { source = "netease"; nativeId = "102" })))
            }, playlistRequest.get("requestId").asString)
            assertFalse(ServerMusic.playlistLoading); assertEquals("Chart", ServerMusic.playlistView?.name)
            assertEquals(listOf("One", "Two"), ServerMusic.playlistView?.tracks?.map { it.name })

            sent.clear(); ServerMusic.requestBatch()
            val batch = sent.last(); assertEquals("batchRequest", batch.get("type").asString)
            assertEquals("charts", batch.getAsJsonObject("body").get("kind").asString)
            assertTrue(ServerMusic.batchRequesting); assertTrue(ServerMusic.requestingSong)
            deliver("result", JsonObject().apply {
                addProperty("ok", true); addProperty("message", "Playlist songs added to the queue")
                addProperty("added", 2); addProperty("skipped", 1); addProperty("failed", 0)
            }, batch.get("requestId").asString)
            assertFalse(ServerMusic.batchRequesting); assertFalse(ServerMusic.requestingSong)
            assertEquals("Added 2 songs to the queue · Skipped 1 duplicates", ServerMusic.requestFeedback)

            ServerMusic.playlistPage(1)
            val pageRequest = sent.last(); assertEquals("playlist", pageRequest.get("type").asString)
            deliver("result", JsonObject().apply { addProperty("ok", false); addProperty("message", "Music catalog failed") }, pageRequest.get("requestId").asString)
            assertFalse(ServerMusic.playlistLoading); assertEquals("Chart", ServerMusic.playlistView?.name)

            ServerMusic.disconnected()
            welcome()
            assertFalse(ServerMusic.catalogAvailable); assertFalse(ServerMusic.batchRequestAvailable)
            sent.clear(); ServerMusic.ensureCatalog("charts"); ServerMusic.refreshCatalog("charts"); ServerMusic.openPlaylist("charts", "101")
            ServerMusic.requestBatch(); assertTrue(sent.isEmpty())
            assertEquals(0, ServerMusic.batchLimit)
        } finally {
            me.sorihiko.dango.i18n.I18n.language = previous
        }
    }

    @Test fun unlimitedBatchLimitSendsMoreThanOneHundredReferences() {
        val previous = me.sorihiko.dango.i18n.I18n.language
        me.sorihiko.dango.i18n.I18n.language = me.sorihiko.dango.i18n.I18n.ENGLISH
        try {
            welcome(catalog = true, batch = true, batchLimit = -1); join()
            assertEquals(-1, ServerMusic.batchLimit)
            sent.clear()
            val tracks = (1..250).map { i ->
                NeteaseTrack(1000L + i, "Track $i", listOf("A"), 180000, "", MusicSource.NETEASE, (1000 + i).toString())
            }
            assertTrue(ServerMusic.requestBatchTracks(tracks))
            val batch = sent.single()
            assertEquals("batchSongs", batch.get("type").asString)
            assertEquals(250, batch.getAsJsonObject("body").getAsJsonArray("tracks").size())
        } finally {
            me.sorihiko.dango.i18n.I18n.language = previous
        }
    }

    @Test fun pushedPlaylistsSendSupportedReferencesIncludingKugou() {
        val previous = me.sorihiko.dango.i18n.I18n.language
        me.sorihiko.dango.i18n.I18n.language = me.sorihiko.dango.i18n.I18n.ENGLISH
        try {
            welcome(catalog = true, batch = true, batchLimit = 3); join()
            deliver("welcome", JsonObject().apply {
                addProperty("epoch", "first"); addProperty("canRequest", true)
                addProperty("catalog", true); addProperty("batchRequest", true); addProperty("batchLimit", 3)
                add("sources", com.google.gson.JsonArray().apply {
                    add(com.google.gson.JsonPrimitive("netease")); add(com.google.gson.JsonPrimitive("qq")); add(com.google.gson.JsonPrimitive("kugou"))
                })
            })
            val kugou = NeteaseTrack(-1, "Kugou", listOf("A"), 180000, "", MusicSource.KUGOU, "b3a52a7a958bf0aed0ebfba2e9a818b7")
            val netease = NeteaseTrack(101, "One", listOf("A"), 180000, "", MusicSource.NETEASE, "101")
            val duplicate = NeteaseTrack(102, "Dup", listOf("A"), 180000, "", MusicSource.NETEASE, "101")
            val cloud = NeteaseTrack(103, "Cloud", listOf("A"), 180000, "", MusicSource.NETEASE, "103").apply { this.cloud = true }
            assertTrue(ServerMusic.canRequestTrack(kugou))
            sent.clear()
            assertTrue(ServerMusic.requestBatchTracks(listOf(kugou, netease, duplicate, cloud)))
            val batch = sent.single()
            assertEquals("batchSongs", batch.get("type").asString)
            val tracks = batch.getAsJsonObject("body").getAsJsonArray("tracks")
            assertEquals(2, tracks.size())
            assertEquals("kugou", tracks[0].getAsJsonObject().get("source").asString)
            assertEquals("B3A52A7A958BF0AED0EBFBA2E9A818B7", tracks[0].getAsJsonObject().get("nativeId").asString)
            assertEquals("netease", tracks[1].getAsJsonObject().get("source").asString)
            assertTrue(ServerMusic.batchRequesting)
            deliver("result", JsonObject().apply {
                addProperty("ok", true); addProperty("message", "Playlist songs added to the queue")
                addProperty("added", 2); addProperty("skipped", 0); addProperty("failed", 0)
            }, batch.get("requestId").asString)
            assertFalse(ServerMusic.batchRequesting)
            assertEquals("Added 2 songs to the queue", ServerMusic.requestFeedback)

            sent.clear()
            assertFalse(ServerMusic.requestBatchTracks(listOf(cloud)))
            assertEquals("No songs from this playlist can be added", ServerMusic.requestFeedback)
            assertTrue(sent.isEmpty())
        } finally {
            me.sorihiko.dango.i18n.I18n.language = previous
        }
    }
}
