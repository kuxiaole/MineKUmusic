package me.sorihiko.dango.musicui

import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.gfx.Texture
import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.music.ServerMusic
import me.sorihiko.dango.music.ServerMusic.ServerLogin
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.utils.Color
import java.io.ByteArrayInputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.math.min
import kotlin.math.round

internal class ServerLoginDialog(screen: MusicScreen) {
    private val ui = screen.ui
    private var texture: Texture? = null
    private var uploaded = ""
    private var opened = ""
    private var openedAt = 0L
    private var generation: String? = null

    fun release() {
        texture?.let { DangoClient.gfx.textures.delete(it) }; texture = null; uploaded = ""
    }
    fun upload() {
        val login = ServerMusic.serverLogin
        if (login == null || login.state != "waiting" || login.expiresAt <= System.nanoTime()) {
            release()
            return
        }
        if (uploaded == login.image) return
        release(); uploaded = login.image
        if (login.image.isEmpty()) return
        try {
            val bytes = Base64.getDecoder().decode(login.image)
            ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
                val readers = ImageIO.getImageReaders(input)
                if (!readers.hasNext()) return
                val reader = readers.next()
                try {
                    reader.input = input
                    if (reader.getWidth(0) !in 32..1024 || reader.getHeight(0) !in 32..1024) return
                    texture = DangoClient.gfx.textures.upload("minekumusic_server_qr", reader.read(0))
                } finally { reader.dispose() }
            }
        } catch (_: Exception) { }
    }

    // 登录开始时记住账号版本。旧弹窗不能替换后来接手的账号。
    private fun renewable(login: ServerLogin): ServerMusic.SharedAccount? {
        if (!login.shared || login.state != "expired" || !ServerMusic.accountSharing) return null
        // 服务端会话有效期 180 秒，两次登录至少间隔 30 秒。
        if (login.expiresAt - System.nanoTime() > 150_000_000_000L) return null
        return ServerMusic.accounts.firstOrNull {
            it.source == login.source && it.generation == generation && it.canShare && !it.busy
        }
    }

    fun draw() {
        val login = ServerMusic.serverLogin ?: return
        val now = System.nanoTime()
        if (opened != login.sessionId) {
            opened = login.sessionId
            openedAt = now
            generation = ServerMusic.accounts.firstOrNull { it.source == login.source }?.generation
        }
        ui.hits.clear()
        val remaining = login.expiresAt - now
        val state = when {
            remaining <= 0 && login.state in activeStates -> "expired"
            login.state == "waiting" && texture == null -> "invalidImage"
            else -> login.state
        }
        val accent = accountColor(login.source)
        val stacked = ui.lw < 556f
        val pad = if (stacked) 16f else if (ui.lw < 674f) 20f else 26f
        val width = min(if (stacked) 336f else 650f, ui.lw - 24f)
        val side = if (stacked) minOf(288f, width - 2 * pad, ui.lh - 310f).coerceAtLeast(64f)
            else min(288f, width - 2 * pad - 288f)
        val height = 2 * pad + if (stacked) side + 248f else maxOf(256f, side)
        val box = LayoutBounds((ui.lw - width) / 2f, (ui.lh - height) / 2f, width, height)
        val inner = box.expand(-pad, -pad)
        val art = LayoutBounds(if (stacked) (ui.lw - side) / 2f else inner.x,
            if (stacked) inner.y else (ui.lh - side) / 2f, side, side)
        val info = if (stacked) inner.copy(y = art.bottom + 20f, height = 228f)
            else inner.copy(x = art.right + 30f, width = inner.right - art.right - 30f)

        ui.ctx.pushOpacity(ui.easeOut((now - openedAt) / 160_000_000f))
        ui.ctx.drawShape(LayoutBounds(0f, 0f, ui.lw, ui.lh), ShapeStyle(Color.BLACK.copy(a = 0.58f)))
        Theme.drawPanel(ui.ctx, box, Theme.WINDOW_RADIUS, shadow = Theme.DIALOG_SHADOW, border = Color.TRANSPARENT)
        if (state == "waiting") {
            ui.card(art, Color.WHITE, 8f)
            // 保持 256 方码在常用缩放下的整像素边界，白色静区不叠加装饰。
            fun snap(v: Float) = round(v * ui.scale) / ui.scale
            val size = snap(art.width - 32f)
            val qr = LayoutBounds(snap(art.x + 16f), snap(art.y + 16f), size, size)
            ui.ctx.drawImage(qr, requireNotNull(texture))
        } else {
            drawRecord(art, state, accent)
        }
        val retry = renewable(login) != null
        drawInfo(info, login, state, accent, retry)
        drawActions(info, login, state, accent, retry, (remaining + 999_999_999L) / 1_000_000_000L)
        ui.ctx.popOpacity()
    }

    private fun drawInfo(b: LayoutBounds, login: ServerLogin, state: String, accent: Color, retry: Boolean) {
        ui.channelArtwork(LayoutBounds(b.x, b.y, 42f, 42f), disc = true)
        ui.text(accountName(login.source), b.x + 52f, b.y + 4f, 16f, accent, Theme.FONT_DISPLAY)
        ui.text(I18n.text(if (login.shared) "Share a music account" else "Server account login"),
            b.x + 52f, b.y + 27f, 11f, Theme.TEXT_SECONDARY)
        val title = I18n.text(when (state) {
            "loading" -> "Loading QR code..."
            "waiting" -> "Scan with the mobile app"
            "scanned" -> "Confirm on your phone"
            "verifying" -> if (login.shared) "Checking membership" else "Verifying server login..."
            "success" -> if (login.shared) "Account shared" else "Server account saved"
            "expired" -> "QR code expired"
            "invalid" -> "Login expired"
            "notMember" -> "No active music membership"
            "unavailable" -> "Verification unavailable"
            "changed" -> "Server account changed"
            "cancelled" -> "Server login cancelled"
            "invalidImage" -> "Failed to get QR code"
            else -> "Login failed"
        })
        val size = if (ui.width(title, 21f, Theme.FONT_DISPLAY) <= b.width) 21f else 17f
        var y = b.y + (b.height - 104f) / 2f
        ui.text(title, b.x, y, size, Theme.TEXT_PRIMARY, Theme.FONT_DISPLAY)
        y += 38f
        fun note(key: String) {
            ui.wrap2(I18n.text(key), b.width, 12f).forEach { line ->
                ui.text(line, b.x, y, 12f, Theme.TEXT_SECONDARY)
                y += 18f
            }
        }
        when (state) {
            "loading", "waiting", "scanned" -> if (login.shared) {
                note("Confirm to share your account with this server.")
                note("Only requests on this platform are free for you. You can stop sharing anytime.")
            } else note("Once confirmed, this account will be saved for server playback.")
            "verifying" -> note(if (login.shared) "Checking login and music membership..." else "Waiting for the server to save this account.")
            "success" -> note(if (login.shared) "Only requests on this platform are free for you. You can stop sharing anytime."
                else "This account is ready for server playback.")
            "notMember" -> note("An active music membership is required to share this account.")
            "invalid" -> note(when (login.source) {
                "qq" -> "QQ Music login is no longer valid. Please log in again."
                "kugou" -> "Kugou login is no longer valid. Please log in again."
                else -> "NetEase login has expired. Please log in again."
            })
            "unavailable" -> note("Membership verification is temporarily unavailable. Please retry.")
            "changed" -> note("The server music account has changed. Please refresh.")
            else -> when {
                retry -> note("Get a new code and scan it with the same app.")
                login.shared -> note("Return to Music accounts to start sharing again.")
                else -> note(I18n.format("Run /music login %s again to get a new code.", login.source))
            }
        }
    }

    private fun drawActions(b: LayoutBounds, login: ServerLogin, state: String, accent: Color, retry: Boolean, seconds: Long) {
        val row = b.copy(y = b.bottom - 36f, height = 36f)
        ui.crispLine(row.x, row.y - 18f, row.right, row.y - 18f, 1f, Theme.SEPARATOR)
        if (state == "waiting" || state == "scanned") {
            val color = if (seconds <= 15) Color.fromRGB(0xffca80) else accent
            val cy = row.y + 18f
            ui.ctx.drawShape(LayoutBounds(row.x + 1f, cy - 7f, 14f, 14f), ShapeStyle(Color.TRANSPARENT, 7f, 1.5f, color))
            ui.line(row.x + 8f, cy - 4f, row.x + 8f, cy, 1.5f, color)
            ui.line(row.x + 8f, cy, row.x + 11f, cy + 2f, 1.5f, color)
            ui.text(I18n.format("%s left", fmtTime(seconds * 1000).padStart(5, '0')),
                row.x + 23f, cy - 5f, 13f, color, Theme.FONT_SEMIBOLD)
        }
        val close = row.copy(x = if (retry) row.x else row.right - 104f, width = 104f)
        val label = I18n.text(when (state) {
            "loading", "waiting", "scanned" -> "Cancel"
            "success" -> "Done"
            else -> "Close"
        })
        ui.channelButton(close, label, if (state == "success") accent else Theme.CARD_HOVER,
            if (state == "success") Theme.PANEL_WINDOW else Theme.TEXT_PRIMARY) {
            if (ServerMusic.serverLogin?.sessionId == login.sessionId) ServerMusic.closeServerLogin()
        }
        if (retry) ui.channelButton(row.copy(x = row.right - 132f, width = 132f),
            I18n.text("New QR code"), accent, Theme.PANEL_WINDOW) {
            if (ServerMusic.serverLogin === login) renewable(login)?.let { account ->
                ServerMusic.closeServerLogin()
                ServerMusic.shareAccount(account)
            }
        }
    }

    private fun drawRecord(b: LayoutBounds, state: String, accent: Color) {
        val mark = when (state) {
            "loading", "verifying" -> hourglass
            "scanned" -> phone
            "success" -> check
            "expired" -> clock
            else -> cross
        }
        val color = when (state) {
            "success" -> Color.fromRGB(0x75e4b6)
            "loading", "scanned", "verifying" -> accent
            else -> Color.fromRGB(0xffca80)
        }
        ui.card(b, mixColor(Theme.PANEL_RAISED, color, 0.07f), 8f)
        ui.channelArtwork(b.scaled(0.82f), disc = true)
        ui.card(b.scaled(0.38f), color, b.width * 0.19f)
        val unit = round(b.width * ui.scale / 48f).coerceAtLeast(1f) / ui.scale
        val icon = b.scaled(mark.size * unit / b.width)
        mark.forEachIndexed { y, row ->
            row.forEachIndexed { x, c ->
                if (c == '#') ui.card(LayoutBounds(icon.x + x * unit, icon.y + y * unit, unit, unit), Theme.PANEL_WINDOW, 0f)
            }
        }
    }

    private companion object {
        val activeStates = setOf("loading", "waiting", "scanned", "verifying")
        val phone = listOf("..#####..", ".##...##.", ".#.....#.", ".#.....#.", ".#.....#.", ".#.....#.", ".#.###.#.", ".##...##.", "..#####..")
        val check = listOf(".........", ".......##", "......###", ".....###.", "##..###..", "######...", ".####....", "..##.....", ".........")
        val clock = listOf("..#####..", ".##...##.", "##..#..##", "#...#...#", "#...##..#", "#....##.#", "##.....##", ".##...##.", "..#####..")
        val hourglass = listOf(".#######.", ".#.....#.", ".#######.", "..#####..", "...###...", "..##.##..", ".#..#..#.", ".#.###.#.", ".#######.")
        val cross = listOf(".........", ".##...##.", ".###.###.", "..#####..", "...###...", "..#####..", ".###.###.", ".##...##.", ".........")
    }
}
