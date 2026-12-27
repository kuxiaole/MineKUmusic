package me.sorihiko.dango.musicui

import com.google.gson.JsonObject
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.DangoMusic
import me.sorihiko.dango.config.ConfigManager
import me.sorihiko.dango.events.TickEvent
import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.module.impls.music.NeteaseMusicModule
import me.sorihiko.dango.music.MusicPlayer
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.music.ServerMusic
import me.sorihiko.dango.platform.Keys
import me.sorihiko.dango.platform.Platform
import me.sorihiko.dango.protocol.MusicProtocol
import org.junit.Assert.*
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO

class ChannelScreenTest {
    companion object {
        private val canvas = PreviewCanvas()
        private var windowWidth = canvas.image.width
        private var windowHeight = canvas.image.height
        private var inGame = false
        private var pressingM = false
        private var openedScreens = 0
        private val module get() = DangoMusic.instance.moduleManager.get(NeteaseMusicModule::class.java)

        @BeforeClass @JvmStatic fun start() {
            val dir = Files.createTempDirectory("mineku-ui-")
            val platform = Proxy.newProxyInstance(Platform::class.java.classLoader, arrayOf(Platform::class.java)) { _, method, args ->
                when (method.name) {
                    "getInGame" -> inGame
                    "isKeyDown" -> pressingM && args[0] == Keys.M
                    "openMusicScreen" -> { openedScreens++; null }
                    "getConfigDir" -> dir
                    "getPlayerName" -> "Preview"
                    "getLanguageCode" -> "zh_cn"
                    "getWindowWidth" -> windowWidth
                    "getWindowHeight" -> windowHeight
                    else -> when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Float.TYPE -> 0f
                        else -> null
                    }
                }
            } as Platform
            DangoClient.start(platform, canvas.gfx)
            ScreenState.context = canvas
            ScreenState.page = Page.PARTY
        }
    }

    private val id = UUID.randomUUID().toString()
    private val sent = mutableListOf<JsonObject>()
    private val assembler = MusicProtocol.Assembler()
    private lateinit var screen: MusicScreen
    private fun last(type: String) = sent.last { it["type"].asString == type }["requestId"].asString
    private fun deliver(type: String, rid: String = "", data: JsonObject.() -> Unit) {
        val body = JsonObject().apply { addProperty("serverId", id); data() }
        MusicProtocol.frames(MusicProtocol.message(type, rid, body)).forEach(ServerMusic::receive)
    }

    @Before fun setup() {
        windowWidth = canvas.image.width
        windowHeight = canvas.image.height
        I18n.language = I18n.CHINESE
        module.setWindowFrame(null)
        ServerMusic.disconnected()
        ServerMusic.connectionOpened()
        ServerMusic.playReady { bytes -> assembler.accept(bytes)?.let { sent += it }; true }
        screen = DangoClient.newMusicScreen {}
    }

    private fun welcome(history: Boolean = true, admin: Boolean = false, catalog: Boolean = false, batch: Boolean = false, batchLimit: Int = 10,
                        sources: List<String> = listOf("netease", "qq")) {
        deliver("welcome") {
            addProperty("channelName", "MineKU Music")
            addProperty("playerId", "me")
            addProperty("canRequest", true)
            addProperty("canVote", true)
            addProperty("admin", admin)
            addProperty("history", history)
            addProperty("accountSharing", true)
            if (catalog) addProperty("catalog", true)
            if (batch) { addProperty("batchRequest", true); addProperty("batchLimit", batchLimit) }
            add("sources", MusicProtocol.GSON.toJsonTree(sources))
        }
        ServerMusic.join()
        deliver("result", last("subscribe")) { addProperty("ok", true); addProperty("message", "Joined server music") }
        snapshot()
        screen.render()
    }

    private fun snapshot(generation: String = "1", busy: Boolean = false, expired: Boolean = false, revision: Int = 1, kugou: String? = null) {
        deliver("snapshot") {
            addProperty("revision", revision)
            addProperty("listeners", 8)
            val rows = mutableListOf(
                mapOf("source" to "netease", "generation" to generation, "state" to if (expired) "invalid" else "valid",
                    "ownContribution" to true, "free" to !expired, "canRemove" to true, "canShare" to expired, "busy" to busy),
                mapOf("source" to "qq", "generation" to "q", "state" to "missing", "canShare" to true))
            if (kugou != null) rows += mapOf("source" to "kugou", "generation" to if (kugou == "missing") "" else "k",
                "state" to kugou, "contributorName" to if (kugou == "valid") "Sharer" else "",
                "ownContribution" to false, "canShare" to (kugou != "valid"), "canRemove" to (kugou == "valid"),
                "free" to false, "busy" to busy)
            add("accounts", MusicProtocol.GSON.toJsonTree(rows))
        }
    }

    private fun visible(label: String) = canvas.labels.any { it.first == label }
    private fun click(text: String) {
        val label = canvas.labels.filter { it.first == text }.maxByOrNull { it.second.y }?.second
            ?: error("Missing $text in ${canvas.labels.map { it.first }}")
        screen.ui.mx = (label.x + label.width / 2f).toInt()
        screen.ui.my = (label.y + label.height / 2f).toInt()
        assertTrue("No hit target for $text", screen.ui.hits.any { it.first.contains(screen.ui.mx, screen.ui.my) })
        screen.mouseClicked(0)
        screen.render()
    }

    // 设置 MINEKU_PREVIEW_DIR 后运行 :common:ui:test，可导出整窗预览。
    private fun preview(name: String) {
        val dir = System.getenv("MINEKU_PREVIEW_DIR") ?: return
        repeat(9) { Thread.sleep(45); screen.render() }
        val frame = module.windowFrame()
        val w = if (frame == null) 950 else 880
        val h = if (frame == null) 630 else 480
        val width = w * 3 / 2 + 48
        val height = h * 3 / 2 + 48
        val image = canvas.image
        val crop = image.getSubimage((image.width - width) / 2, (image.height - height) / 2, width, height)
        ImageIO.write(crop, "png", File(dir, "$name.png"))
    }

    @Test fun onlyTheChatCommandResetsTheRememberedPlayerPage() {
        val previous = ScreenState.page
        val expanded = ScreenState.nowPlaying
        val enabled = module.enabled
        val updates = module.checkUpdates.get()
        try {
            module.checkUpdates.set(false)
            module.enabled = true
            ScreenState.page = Page.SETTINGS
            ScreenState.nowPlaying = true
            inGame = true
            openedScreens = 0
            pressingM = true
            module.onTick(TickEvent)
            assertEquals(1, openedScreens)
            assertEquals(Page.SETTINGS, ScreenState.page)
            assertTrue(ScreenState.nowPlaying)
            pressingM = false
            deliver("welcome") { addProperty("epoch", "first") }
            deliver("openMenu") { addProperty("epoch", "first") }
            repeat(2) { module.onTick(TickEvent) }
            assertEquals(2, openedScreens)
            assertEquals(Page.HOME, ScreenState.page)
            assertFalse(ScreenState.nowPlaying)
            assertFalse(ServerMusic.joined)
        } finally {
            inGame = false
            pressingM = false
            ScreenState.page = previous
            ScreenState.nowPlaying = expanded
            module.enabled = enabled
            module.checkUpdates.set(updates)
        }
    }

    @Test fun menuFontSizeChangesTextAndMeasurementWithoutResizingTheWindow() {
        val previous = ScreenState.page
        val tab = ScreenState.settingsTab
        try {
            ScreenState.page = Page.SETTINGS
            ScreenState.settingsTab = 0
            screen.render()
            val normal = canvas.labels.first { it.first == "菜单字号" }.second.height
            val text = "MineKU 音乐"
            val width = screen.ui.width(text, 12f)
            val scale = screen.ui.scale
            click("100%")
            repeat(3) { screen.keyTyped('\b', Keys.BACK) }
            "120".forEach { screen.keyTyped(it, Keys.NONE) }
            screen.keyTyped('\r', Keys.RETURN)
            screen.render()
            assertTrue(visible("120%"))
            assertEquals(normal * 1.2f, canvas.labels.first { it.first == "菜单字号" }.second.height, 0.1f)
            assertTrue(screen.ui.width(text, 12f) > width)
            assertTrue(screen.ui.width(screen.ui.trim(text, width, 12f), 12f) <= width)
            assertEquals(scale, screen.ui.scale, 0f)
            preview("settings-large")
            val config = ConfigManager(DangoMusic.instance.moduleManager, DangoClient.platform.configDir.resolve("font-test.json"))
            repeat(3) { config.onTick(TickEvent) }
            config.saveIfChanged()
            module.menuFontSize.setValue(70)
            screen.render()
            assertTrue(visible("80%"))
            assertTrue(screen.ui.width(text, 12f) < width)
            config.load()
            assertEquals(120, module.menuFontSize.value)
            ScreenState.page = Page.PARTY
            welcome()
            preview("channel-large")
            click("音乐账号")
            assertTrue(visible("撤回共享"))
        } finally {
            module.menuFontSize.setValue(100)
            ScreenState.page = previous
            ScreenState.settingsTab = tab
        }
    }

    @Test fun emptyChannelShowsArtworkAndFocusesSearch() {
        screen.render()
        assertTrue(visible("当前服务器未提供全服音乐"))
        preview("offline")
        welcome()
        val deadline = System.nanoTime() + 3_000_000_000L
        while (canvas.images.size < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10)
            screen.render()
        }
        assertTrue(canvas.images.any { it.width > 200f })
        assertTrue(canvas.images.any { it.width == 48f })
        preview("channel")
        click("搜索点歌")
        assertTrue(screen.textInputActive)
        "夜曲".forEach { screen.keyTyped(it, Keys.NONE) }
        preview("search")
        screen.keyTyped('\r', Keys.RETURN)
        assertEquals("夜曲", sent.last().getAsJsonObject("body")["query"].asString)
        click("全服队列")
        assertFalse(screen.textInputActive)
    }

    @Test fun catalogBrowsesChartsOpensPlaylistAndAddsWholePlaylist() {
        welcome(catalog = true, batch = true)
        click("搜索点歌")
        assertTrue(visible("排行榜"))
        assertTrue(visible("歌单"))
        click("排行榜")
        val catalogRequest = sent.last { it["type"].asString == "catalog" }
        assertEquals("charts", catalogRequest.getAsJsonObject("body")["kind"].asString)
        deliver("catalogResults", catalogRequest["requestId"].asString) {
            addProperty("source", "netease"); addProperty("kind", "charts"); addProperty("page", 0); addProperty("hasNext", false)
            add("items", MusicProtocol.GSON.toJsonTree(listOf(mapOf("id" to "101", "name" to "飙升榜", "coverUrl" to "", "trackCount" to 100, "group" to "官方榜"))))
        }
        screen.render()
        assertTrue(visible("飙升榜"))
        click("飙升榜")
        val playlistRequest = sent.last { it["type"].asString == "playlist" }
        assertEquals("101", playlistRequest.getAsJsonObject("body")["id"].asString)
        deliver("playlistTracks", playlistRequest["requestId"].asString) {
            addProperty("source", "netease"); addProperty("kind", "charts"); addProperty("id", "101")
            addProperty("name", "飙升榜"); addProperty("coverUrl", ""); addProperty("trackCount", 2)
            addProperty("page", 0); addProperty("hasNext", false)
            add("tracks", MusicProtocol.GSON.toJsonTree(listOf(mapOf("id" to 101L, "source" to "netease", "nativeId" to "101",
                "name" to "合成歌曲", "artists" to listOf("合成歌手"), "durationMs" to 180000L, "coverUrl" to ""))))
        }
        screen.render()
        assertTrue(visible("合成歌曲"))
        assertTrue(visible("整单加入"))
        click("整单加入")
        val batch = sent.last { it["type"].asString == "batchRequest" }
        assertEquals("netease", batch.getAsJsonObject("body")["source"].asString)
        assertEquals("101", batch.getAsJsonObject("body")["id"].asString)
        deliver("result", batch["requestId"].asString) {
            addProperty("ok", true); addProperty("message", "Playlist songs added to the queue")
            addProperty("added", 2); addProperty("skipped", 0); addProperty("failed", 0)
        }
        screen.render()
        assertFalse(ServerMusic.batchRequesting)
        assertTrue(ServerMusic.requestFeedback.contains("2"))
        assertTrue(visible("整单加入"))
    }

    @Test fun pastedPlaylistLinkOpensPlaylistFromSearchField() {
        welcome(catalog = true)
        click("搜索点歌")
        "https://music.163.com/#/playlist?id=3778678".forEach { screen.keyTyped(it, Keys.NONE) }
        screen.keyTyped('\r', Keys.RETURN)
        val playlistRequest = sent.last { it["type"].asString == "playlist" }
        val body = playlistRequest.getAsJsonObject("body")
        assertEquals("netease", body["source"].asString)
        assertEquals("playlists", body["kind"].asString)
        assertEquals("3778678", body["id"].asString)
    }

    @Test fun accountButtonsStayReachableAndOldConfirmationExpires() {
        welcome()
        click("音乐账号")
        assertFalse(sent.any { it["type"].asString == "history" })
        preview("accounts")
        module.setWindowFrame(floatArrayOf(200f / 1280, 160f / 800, 880f / 1280, 480f / 800))
        screen.render()
        click("撤回共享")
        preview("confirm")
        assertTrue(visible("确认撤回"))
        assertFalse(sent.any { it["type"].asString == "withdrawAccount" })
        snapshot("2")
        screen.render()
        assertFalse(visible("确认撤回"))
        click("撤回共享")
        click("确认撤回")
        assertEquals("2", sent.single { it["type"].asString == "withdrawAccount" }.getAsJsonObject("body")["generation"].asString)
        snapshot("2", busy = true)
        screen.render()
        assertFalse(visible("撤回共享"))
        click("扫码共享")
        assertEquals("qq", sent.last().getAsJsonObject("body")["source"].asString)
    }

    private val payload = "MineKU local preview / offline test / " + "0123456789".repeat(5)
    private val code by lazy {
        val qr = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 256, 256, mapOf(EncodeHintType.MARGIN to 1))
        val image = BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB)
        for (x in 0..255) for (y in 0..255) image.setRGB(x, y, if (qr[x, y]) 0 else 0xffffff)
        val png = ByteArrayOutputStream().apply { ImageIO.write(image, "png", this) }
        Base64.getEncoder().encodeToString(png.toByteArray())
    }

    private fun login(state: String, shared: Boolean = true, source: String = "qq", ms: Int = 120_000, image: String = code) {
        deliver("serverLogin") {
            addProperty("sessionId", "preview")
            addProperty("source", source)
            addProperty("shared", shared)
            addProperty("state", state)
            addProperty("expiresInMs", ms)
            addProperty("image", image)
        }
        screen.render()
    }

    private fun readQr() {
        // 等弹窗及播放器入场淡入结束后，读取含白色静区的实际画面。
        Thread.sleep(340)
        screen.render()
        val qr = requireNotNull(canvas.qrBounds)
        assertEquals(qr.width, qr.height, 0f)
        val scale = screen.ui.scale
        val bounds = qr.expand(14f, 14f)
        val size = (bounds.width * scale).toInt()
        val pixels = canvas.image.getRGB((bounds.x * scale).toInt(), (bounds.y * scale).toInt(), size, size, null, 0, size)
        val bitmap = BinaryBitmap(GlobalHistogramBinarizer(RGBLuminanceSource(size, size, pixels)))
        assertEquals(payload, QRCodeReader().decode(bitmap).text)
    }

    @Test fun onlyActiveLoginShowsQrAndInterceptsChannelClicks() {
        welcome()
        click("音乐账号")
        login("loading", image = "")
        assertNull(canvas.qrBounds)
        login("waiting")
        preview("scan")
        assertEquals(1, screen.ui.hits.size)
        assertTrue(canvas.qrBounds!!.width > 212f)
        readQr()
        login("scanned", ms = 12_000)
        preview("scanned")
        assertNull(canvas.qrBounds)
        assertTrue(visible("已扫码，请在手机上确认"))
        login("verifying")
        assertTrue(visible("正在验证会员资格"))
        assertNull(canvas.qrBounds)
        login("success", ms = 0)
        preview("success")
        assertTrue(visible("共享成功"))
        assertNull(canvas.qrBounds)
        click("完成")
        assertNull(ServerMusic.serverLogin)
    }

    @Test fun onlyExpiredSharedSessionCanRenewOnce() {
        welcome()
        click("音乐账号")
        login("waiting", ms = 0)
        assertNull(canvas.qrBounds)
        assertEquals(1, screen.ui.hits.size)
        login("expired", ms = 170_000)
        assertFalse(visible("重新获取"))
        login("expired", ms = 0)
        preview("expired")
        assertNull(canvas.qrBounds)
        assertEquals(2, screen.ui.hits.size)
        val retry = screen.ui.hits.last().second
        click("重新获取")
        retry()
        val message = sent.single { it["type"].asString == "contributeAccount" }.getAsJsonObject("body")
        assertEquals("qq", message["source"].asString)
        assertEquals("q", message["generation"].asString)
        assertNull(ServerMusic.serverLogin)
    }

    @Test fun staleRenewalDoesNotReplaceANewAccount() {
        welcome()
        snapshot(expired = true)
        login("expired", source = "netease")
        assertTrue(visible("重新获取"))
        val retry = screen.ui.hits.last().second
        snapshot("2", expired = true, revision = 2)
        retry()
        assertFalse(sent.any { it["type"].asString == "contributeAccount" })
        screen.render()
        assertFalse(visible("重新获取"))
        click("关闭")
        assertNull(ServerMusic.serverLogin)
    }

    @Test fun adminLoginUsesItsOwnRecoveryAndSupportsSmallWindows() {
        I18n.language = I18n.ENGLISH
        welcome(admin = true)
        login("waiting", shared = false, source = "netease")
        preview("scan-admin")
        assertTrue(visible("Server account login"))
        assertFalse(visible("Share a music account"))
        windowWidth = 320
        windowHeight = 240
        screen.render()
        readQr()
        assertTrue(screen.ui.hits.single().first.right <= screen.ui.lw)
        windowWidth = 240
        windowHeight = 320
        screen.render()
        readQr()
        assertTrue(screen.ui.hits.single().first.bottom <= screen.ui.lh)
        login("expired", shared = false, source = "netease", ms = 0)
        assertTrue(canvas.labels.any { it.first.contains("/music login netease") })
        assertEquals(1, screen.ui.hits.size)
        screen.keyTyped('\u0000', Keys.ESCAPE)
        assertNull(ServerMusic.serverLogin)
        assertFalse(sent.any { it["type"].asString == "contributeAccount" })
    }

    @Test fun brokenImageAndFailuresHideQr() {
        welcome()
        login("waiting", image = "invalid!")
        assertTrue(visible("获取二维码失败"))
        for (state in listOf("error", "cancelled", "changed", "unavailable", "notMember", "invalid")) {
            login(state)
            if (state == "invalid") assertTrue(visible("登录已失效"))
            if (state == "unavailable") assertTrue(visible("暂时无法验证"))
            assertNull(canvas.qrBounds)
            assertTrue(visible("关闭"))
            assertEquals(1, screen.ui.hits.size)
        }
    }

    @Test fun longContributorAndGracePeriodDoNotCoverActions() {
        module.setWindowFrame(floatArrayOf(200f / 1280, 160f / 800, 880f / 1280, 480f / 800))
        welcome()
        deliver("snapshot") {
            addProperty("revision", 2)
            add("accounts", MusicProtocol.GSON.toJsonTree(listOf(
                mapOf("source" to "netease", "state" to "valid", "contributorName" to "Player".repeat(10)),
                mapOf("source" to "qq", "generation" to "q", "state" to "unavailable", "ownContribution" to true, "free" to true,
                    "graceRemainingMs" to 180_000, "canShare" to true, "canRemove" to true)
            )))
        }
        click("音乐账号")
        val owner = canvas.labels.first { it.first.startsWith(" Player") }
        assertTrue(owner.first.endsWith("..."))
        val note = canvas.labels.first { it.first.startsWith("免费点歌权益") }.second
        val actions = canvas.labels.filter { it.first == "扫码共享" || it.first == "撤回共享" }
        assertEquals(2, actions.size)
        assertTrue(actions.all { it.second.y > note.bottom && it.second.x > owner.second.right })
        click("撤回共享")
        snapshot(busy = true)
        screen.render()
        assertTrue(visible("确认撤回"))
        snapshot(revision = 3)
        screen.render()
        assertFalse(visible("确认撤回"))
    }

    @Test fun legacyChannelWithoutHistoryAndEnglishControls() {
        I18n.language = I18n.ENGLISH
        module.setWindowFrame(floatArrayOf(200f / 1280, 160f / 800, 880f / 1280, 480f / 800))
        welcome(history = false)
        snapshot(expired = true)
        screen.render()
        assertFalse(visible("Play history"))
        click("Music accounts")
        preview("english")
        click("Stop sharing")
        click("Cancel")
        assertTrue(visible("Stop sharing"))
    }

    private fun snapshotWithAccounts(rows: List<Map<String, Any?>>, revision: Int = 2) {
        deliver("snapshot") {
            addProperty("revision", revision)
            addProperty("listeners", 8)
            add("accounts", MusicProtocol.GSON.toJsonTree(rows))
        }
    }

    @Test fun kugouAccountOffersScanToShareForRegularPlayers() {
        welcome(sources = listOf("netease", "qq", "kugou"))
        snapshotWithAccounts(listOf(mapOf("source" to "kugou", "generation" to "", "state" to "missing",
            "contributorName" to "", "ownContribution" to false, "canShare" to true,
            "canRemove" to false, "free" to false, "busy" to false)))
        screen.render()
        click("音乐账号")
        assertTrue(visible("酷狗音乐"))
        assertTrue(visible("暂无共享会员"))
        assertFalse(visible("服务器账号"))
        click("扫码共享")
        val request = sent.last { it["type"].asString == "contributeAccount" }
        assertEquals("kugou", request.getAsJsonObject("body")["source"].asString)
        assertEquals("", request.getAsJsonObject("body")["generation"].asString)
        login("waiting", source = "kugou")
        assertTrue(visible("共享音乐账号"))
    }

    @Test fun kugouSharedAccountShowsContributorAndHidesShareButton() {
        welcome(sources = listOf("netease", "qq", "kugou"))
        snapshotWithAccounts(listOf(mapOf("source" to "kugou", "generation" to "k", "state" to "valid",
            "contributorName" to "Sharer", "ownContribution" to false, "canShare" to false,
            "canRemove" to false, "free" to false, "busy" to false)))
        screen.render()
        click("音乐账号")
        assertTrue(visible("酷狗音乐"))
        assertTrue(canvas.labels.any { it.first.contains("Sharer") })
        assertFalse(visible("扫码共享"))
        assertFalse(visible("移除账号"))
        assertFalse(sent.any { it["type"].asString == "contributeAccount" })
    }

    @Test fun kugouSourceIsSelectableAndReportsInvalidSharedLogin() {
        welcome(sources = listOf("netease", "qq", "kugou"))
        click("搜索点歌")
        assertTrue(visible("酷狗"))
        click("酷狗")
        assertEquals(me.sorihiko.dango.music.MusicSource.KUGOU, ServerMusic.searchSource)
        click("音乐账号")
        login("invalid", source = "kugou")
        assertTrue(visible("登录已失效"))
        assertTrue(canvas.labels.any { it.first.contains("酷狗登录已失效") })
        assertNull(canvas.qrBounds)
    }

    @Test fun playingChannelKeepsQueueAndVotingSeparate() {
        welcome()
        val songs = listOf("夜航", "Midnight Signal", "橘色海岸", "Late Check-out", "夏日的回声", "下一站", "Afterglow", "夜晚的风")
        val entries = songs.mapIndexed { i, name ->
            val track = MusicProtocol.Track(i + 1L, name, listOf("MineKU Studio"), 228_000, "")
            MusicProtocol.Entry(track, if (i == 1) "me" else "player", "Listener${i + 1}")
        }
        deliver("snapshot") {
            addProperty("revision", 2)
            addProperty("listeners", 8)
            addProperty("ready", true)
            addProperty("positionMs", 81_000)
            addProperty("votesRequired", 5)
            addProperty("votes", 2)
            add("current", MusicProtocol.GSON.toJsonTree(entries.first()))
        }
        deliver("queuePage", last("queue")) {
            addProperty("queueRevision", 2)
            addProperty("beforePageMs", 0)
            addProperty("total", entries.size - 1)
            add("entries", MusicProtocol.GSON.toJsonTree(entries.drop(1)))
        }
        MusicPlayer.restoreQueue(listOf(ServerMusic.toTrack(entries.first().track)), 0, 81_000, true)
        screen.render()
        preview("playing")
        assertTrue(visible("Midnight Signal"))
        click("切歌投票")
        assertEquals("vote", sent.last()["type"].asString)
        click("播放历史")
        assertEquals("history", sent.last()["type"].asString)
        assertFalse(visible("Midnight Signal"))
    }
}
