package me.sorihiko.dango.musicui

import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.music.MusicSource
import me.sorihiko.dango.music.ServerMusic
import me.sorihiko.dango.music.ServerMusic.SharedAccount
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.utils.Color
import kotlin.math.min

internal fun accountColor(source: String) = when (source) {
    "qq" -> Color.fromRGB(0x62e6b6)
    "kugou" -> Color.fromRGB(0x4aa8ff)
    else -> Color.fromRGB(0xff8492)
}
internal fun accountName(source: String) = I18n.text(when (source) {
    "qq" -> "QQ Music"
    "kugou" -> "Kugou Music"
    else -> "NetEase Cloud Music"
})
internal fun sourceLabel(source: String) = I18n.text(MusicSource.values().firstOrNull { it.key == source }?.label ?: "NetEase")

internal class ChannelAccounts(private val ui: Ui) {
    private var pending: SharedAccount? = null

    fun cancel() { pending = null }

    // 服务器会定期重发快照。只有同一平台、同一代且权限仍然有效时才保留确认。
    private fun current(a: SharedAccount) = ServerMusic.accounts.firstOrNull {
        it.source == a.source && it.generation == a.generation && !it.busy
    }

    fun draw(b: LayoutBounds) {
        val accounts = ServerMusic.accounts
        pending = pending?.let(::current)?.takeIf { it.canRemove }
        if (accounts.isEmpty()) {
            ui.channelText(b, I18n.text("Checking account..."), b.y + b.height / 2f, 13f, Theme.TEXT_SECONDARY)
            return
        }
        val compact = b.height < 300f
        val gap = if (compact) 12f else 16f
        val header = if (compact) 30f else 76f
        val height = min(266f, b.height - header)
        val width = min(376f, (b.width - gap * (accounts.size - 1)) / accounts.size)
        val x = b.x + (b.width - (width * accounts.size + gap * (accounts.size - 1))) / 2f
        val y = b.y + (b.height - height - header) * 0.34f
        if (!compact) ui.text(I18n.text("Music accounts"), x, y + 5f, 21f, Theme.TEXT_PRIMARY, Theme.FONT_DISPLAY)
        val benefit = I18n.text("Scan to log in and share your music account with the whole server. Requests on that platform are free while shared.")
        ui.text(ui.trim(benefit, b.right - x, 12f), x, y + if (compact) 2f else 39f, 12f, Theme.TEXT_SECONDARY)
        accounts.forEachIndexed { index, account ->
            val card = LayoutBounds(x + index * (width + gap), y + header, width, height)
            drawAccount(card, account)
        }
    }

    private fun drawAccount(b: LayoutBounds, a: SharedAccount) {
        val accent = accountColor(a.source)
        val muted = mixColor(Theme.TEXT_PRIMARY, accent, 0.32f).copy(a = 0.76f)
        val surface = mixColor(Theme.PANEL_RAISED, accent, 0.065f)
        ui.ctx.drawShape(b, ShapeStyle(surface, 8f, 1f, accent.copy(a = 0.17f)))
        val dense = b.height < 226f || b.width < 248f
        val pad = if (dense) 14f else 20f
        val inner = b.expand(-pad, -pad)
        val buttons = inner.copy(y = inner.bottom - 32f, height = 32f)
        val hasButtons = !a.busy && (a.canShare || a.canRemove)
        val detailsY = if (hasButtons) buttons.y - (if (dense) 58f else 76f) else inner.bottom - 51f
        val r = min(b.width * 0.245f, (detailsY - b.y - 24f) / 2f)
        val showRecord = b.width >= 217f && r >= 24f
        if (showRecord) drawRecord(b, r, accent)
        val size = if (dense) 16f else 18f
        val titleSpace = inner.width - if (showRecord) r else 0f
        val name = accountName(a.source)
        val title = if (ui.width(name, size, Theme.FONT_DISPLAY) <= titleSpace) name else sourceLabel(a.source)
        ui.text(title, inner.x, inner.y + 4f, size, Theme.TEXT_PRIMARY, Theme.FONT_DISPLAY)
        val state = I18n.text(when (a.state) {
            "valid" -> "Available"
            "missing" -> "Not configured"
            "invalid" -> "Login expired"
            "nonMember" -> "Membership inactive"
            "unavailable" -> "Verification unavailable"
            else -> "Checking account..."
        })
        val status = when (a.state) {
            "valid" -> Color.fromRGB(0x75e4b6)
            "invalid", "nonMember", "unavailable" -> Color.fromRGB(0xffca80)
            else -> muted
        }
        val sy = inner.y + if (dense) 32f else 38f
        ui.card(LayoutBounds(inner.x, sy + 1.5f, 6f, 6f), status, 3f)
        ui.text(ui.trim(state, titleSpace - 13f, 11f), inner.x + 12f, sy, 11f, status, Theme.FONT_MEDIUM)

        val owner = when {
            a.own -> I18n.text("Shared by you")
            a.contributor.isNotBlank() -> I18n.format("Shared by %s", a.contributor)
            a.state == "missing" -> I18n.text("No shared membership")
            a.state == "checking" -> ""
            else -> I18n.text("Provided by the server")
        }
        val removing = pending?.source == a.source && pending?.generation == a.generation
        val seconds = ((a.graceUntil - System.nanoTime()) / 1_000_000_000L).coerceAtLeast(0)
        val note = when {
            removing -> I18n.text(if (a.own) "Stop sharing this membership?" else "Remove this server account?")
            a.busy -> I18n.text("Account login in progress...")
            a.free && a.state == "unavailable" && seconds > 0 -> I18n.format("Free requests for %s more seconds", seconds)
            a.free && a.state == "valid" -> I18n.text("Your requests on this platform are free.")
            a.own -> I18n.text("Free requests resume after verification.")
            a.state == "missing" -> I18n.text("An active music membership is required.")
            a.state == "valid" -> I18n.text("Available for channel playback")
            else -> ""
        }
        val shown = ui.trim(owner, inner.width, 13f, Theme.FONT_SEMIBOLD)
        ui.text(shown, inner.x, detailsY, 13f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        if (owner != shown) ui.tooltip(inner.copy(y = detailsY, height = 16f), ui.trim(owner, ui.lw - 40f, 10f))
        ui.wrap2(note, inner.width, 11f).forEachIndexed { index, line ->
            ui.text(line, inner.x, detailsY + 22f + index * 15f, 11f, if (removing) Theme.TEXT_PRIMARY else muted)
        }
        if (!hasButtons) return
        val first = buttons.copy(width = (inner.width - 8f) * 0.48f)
        val last = buttons.copy(x = first.right + 8f, width = buttons.right - first.right - 8f)
        if (removing) {
            ui.channelButton(first, I18n.text("Cancel")) { cancel() }
            ui.channelButton(last, I18n.text(if (a.own) "Confirm stop" else "Confirm removal"),
                Color.fromRGB(0xff8794), Theme.PANEL_WINDOW) {
                if (pending == a) current(a)?.takeIf { it.canRemove }?.let(ServerMusic::withdrawAccount)
                cancel()
            }
            return
        }
        if (a.canRemove) {
            ui.channelButton(if (a.canShare) first else buttons, I18n.text(if (a.own) "Stop sharing" else "Remove account")) {
                pending = current(a)?.takeIf { it.canRemove }
            }
        }
        if (a.canShare) {
            ui.channelButton(if (a.canRemove) last else buttons, I18n.text("Scan to share"), accent, Theme.PANEL_WINDOW) {
                cancel()
                current(a)?.takeIf { it.canShare }?.let(ServerMusic::shareAccount)
            }
        }
    }

    /** 从唱片套右边露出的半张黑胶，唱标跟平台配色一致。 */
    private fun drawRecord(b: LayoutBounds, r: Float, accent: Color) {
        val cx = b.right - r * 0.08f
        val cy = b.y + r + 13f
        fun disc(radius: Float) = LayoutBounds(cx - radius, cy - radius, radius * 2, radius * 2)
        ui.beginClip(b.copy(width = b.width - 1f))
        ui.card(disc(r), Theme.PANEL_WINDOW, r)
        for (i in 0..5) {
            val groove = r * (0.48f + i * 0.085f)
            ui.ctx.drawShape(disc(groove), ShapeStyle(Color.TRANSPARENT, groove, 1f, accent.copy(a = 0.17f)))
        }
        ui.card(disc(r * 0.35f), accent, r * 0.35f)
        ui.card(disc(r * 0.075f), Theme.PANEL_WINDOW, r * 0.075f)
        ui.endClip()
    }
}
