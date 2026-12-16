package me.sorihiko.dango.musicui

import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.music.CoverCache
import me.sorihiko.dango.music.ServerMusic
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.utils.Color
import kotlin.math.min

internal fun Ui.channelArtwork(b: LayoutBounds, disc: Boolean = false) {
    val art = CoverCache.channelCover(disc)
    if (art != null) {
        ctx.drawImage(b, art)
        return
    }
    // 首帧后台纹理还未上传时也显示唱片。
    if (!disc) card(b, Accent.DEFAULT, b.width * 0.06f)
    card(if (disc) b else b.scaled(0.74f), Theme.PANEL_WINDOW, b.width * 0.5f)
    card(b.scaled(0.32f), Color.WHITE, b.width * 0.16f)
    card(b.scaled(0.12f), Accent.DEFAULT, b.width * 0.06f)
}

internal fun Ui.channelText(b: LayoutBounds, label: String, y: Float, size: Float, color: Color,
                            font: String = Theme.FONT_REGULAR) {
    val shown = trim(label, b.width, size, font)
    text(shown, b.x + (b.width - width(shown, size, font)) / 2f, y, size, color, font)
    if (label != shown) tooltip(LayoutBounds(b.x, y - 3f, b.width, size + 6f), trim(label, lw - 40f, 10f))
}

internal fun Ui.channelButton(b: LayoutBounds, label: String, fill: Color = Theme.CARD_HOVER,
                              textColor: Color = Theme.TEXT_PRIMARY, action: () -> Unit) {
    card(b, if (hover(b)) mixColor(fill, Color.WHITE, 0.12f) else fill, b.height / 2f)
    val size = if (width(label, 12f, Theme.FONT_SEMIBOLD) <= b.width - 14f) 12f else 11f
    channelText(b.expand(-5f, 0f), label, b.y + b.height / 2f - size * 0.39f - 0.5f, size, textColor, Theme.FONT_SEMIBOLD)
    hits += b to action
}

internal class ChannelPlayer(private val ui: Ui) {
    private val channel = ServerMusic

    fun unavailable(b: LayoutBounds) {
        val side = min(210f, min(b.width, b.height - 78f)).coerceAtLeast(0f)
        val cover = LayoutBounds(b.x + (b.width - side) / 2f, b.y + (b.height - side - 68f) / 2f, side, side)
        ui.channelArtwork(cover)
        ui.channelText(b, I18n.text("Server Music"), cover.bottom + 21f, 20f, Theme.TEXT_PRIMARY, Theme.FONT_DISPLAY)
        ui.channelText(b, I18n.message(channel.status), cover.bottom + 53f, 12f, Theme.TEXT_SECONDARY)
    }

    fun draw(b: LayoutBounds) {
        val entry = channel.current
        val compact = b.height < 390f
        val title = entry?.track?.name ?: I18n.text("Waiting for song requests")
        val listeners = I18n.format("%d listeners", channel.listeners)
        val name = channel.channelName.ifBlank { I18n.text("Server Music") }
        val width = ui.width(listeners, 11f)
        val label = ui.trim(name, b.width - width - 38f, 14f, Theme.FONT_SEMIBOLD)
        val cy = b.y + 16f
        val color = if (channel.joined) RED else Theme.TEXT_SECONDARY
        for (i in 0..3) {
            val h = when (i) { 0 -> 7f; 1 -> 16f; 2 -> 11f; else -> 6f }
            ui.card(LayoutBounds(b.x + i * 4f, cy - h / 2, 2.5f, h), color, 1.25f)
        }
        ui.text(label, b.x + 23f, cy - 6f, 14f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        if (label != name) ui.tooltip(b.copy(height = 32f), ui.trim(name, ui.lw - 40f, 10f))
        ui.text(listeners, b.right - width, cy - 4.5f, 11f, Theme.TEXT_SECONDARY)

        val controls = LayoutBounds(b.x, b.bottom - if (compact) 34f else 44f, b.width, if (compact) 30f else 34f)
        val coverTop = b.y + if (compact) 42f else 54f
        val infoHeight = when {
            entry == null -> if (compact) 62f else 85f
            compact -> 100f
            else -> 127f
        }
        val available = controls.y - coverTop - infoHeight
        val side = min(b.width, available).coerceAtLeast(0f)
        val cover = LayoutBounds(b.x + (b.width - side) / 2f, coverTop + (available - side) / 2f, side, side)
        val art = entry?.let { CoverCache.trackRoundedLarge(channel.toTrack(it.track), 0.06f) }
        if (art != null) ui.ctx.drawImage(cover, art) else ui.channelArtwork(cover)
        ui.ctx.drawShape(cover, ShapeStyle(Color.TRANSPARENT, side * 0.06f, 1f, Theme.PANEL_BORDER))

        val titleY = cover.bottom + if (compact) 13f else 21f
        ui.channelText(b, title, titleY, if (compact) 16f else 19f, Theme.TEXT_PRIMARY, Theme.FONT_DISPLAY)
        val subY = titleY + if (compact) 24f else 30f
        if (entry == null) {
            ui.channelText(b, I18n.text(if (channel.joined) "Listening to server music" else "Not joined"),
                subY, 12f, Theme.TEXT_SECONDARY)
        } else {
            val artist = entry.track.artists.joinToString(" / ")
            val requester = if (channel.automatic) I18n.text("Autoplay") else I18n.format("Requested by %s", entry.requesterName)
            ui.channelText(b, listOf(artist, requester).filter { it.isNotEmpty() }.joinToString(" · "),
                subY, 12f, Theme.TEXT_SECONDARY)
            val pos = channel.expectedPosition()
            val duration = entry.track.durationMs
            val y = controls.y - if (compact) 33f else 40f
            ui.progressBar(LayoutBounds(b.x, y, b.width, 3f), if (duration > 0) pos.toFloat() / duration else 0f)
            ui.text(fmtTime(pos), b.x, y + 11f, 10f, Theme.TEXT_SECONDARY)
            if (channel.channelPaused) ui.channelText(b, I18n.text("Channel paused"), y + 11f, 10f, Theme.TEXT_PRIMARY)
            val end = fmtTime(duration)
            ui.text(end, b.right - ui.width(end, 10f), y + 11f, 10f, Theme.TEXT_SECONDARY)
        }
        val vote = entry != null && channel.joined && channel.canVote
        val leaveWidth = if (vote) (controls.width - 10f) * 0.46f else controls.width
        if (vote) {
            val voteWidth = controls.width - leaveWidth - 10f
            ui.channelButton(controls.copy(width = voteWidth), I18n.format("Skip vote %d/%d", channel.votes, channel.votesRequired),
                Theme.TEXT_PRIMARY, Theme.PANEL_WINDOW) { if (entry === channel.current) channel.vote() }
        }
        val join = controls.copy(x = controls.right - leaveWidth, width = leaveWidth)
        if (channel.joined) ui.channelButton(join, I18n.text("Leave channel")) { channel.leave() }
        else ui.channelButton(join, I18n.text("Join channel"), Theme.TEXT_PRIMARY, Theme.PANEL_WINDOW) { channel.join() }
    }
}
