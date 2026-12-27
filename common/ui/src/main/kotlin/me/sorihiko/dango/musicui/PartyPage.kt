package me.sorihiko.dango.musicui

import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.music.CoverCache
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.music.PlaylistLinks
import me.sorihiko.dango.music.ServerMusic
import me.sorihiko.dango.platform.Keys
import me.sorihiko.dango.protocol.MusicProtocol
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.utils.Color
import kotlin.math.max
import kotlin.math.min

internal class PartyPage(private val screen: MusicScreen) {
    private enum class Tab(val title: String) {
        QUEUE("Channel queue"), SEARCH("Request a song"), HISTORY("Play history"), ACCOUNTS("Music accounts")
    }

    private enum class Browse { SEARCH, CHARTS, PLAYLISTS }

    private val ui = screen.ui
    private val player = ChannelPlayer(ui)
    private val accounts = ChannelAccounts(ui)
    private val channel = ServerMusic
    private var query = ""
    private var submitted = ""
    var codeFocused = false
    var codeRect = LayoutBounds(); private set
    var area = LayoutBounds(); private set
    private var selected = Tab.QUEUE
    private var browse = Browse.SEARCH
    private var indicator = 0f
    private var fade = 1f
    private var scrollOffset = 0
    private val sourcePosition = Spring(320f, 26f)

    private fun select(tab: Tab) {
        if (selected != tab) {
            selected = tab
            scrollOffset = 0
            accounts.cancel()
            fade = 0.45f
        }
        codeFocused = selected == Tab.SEARCH
        screen.top.searchFocused = false
        screen.tracks.filterFocused = false
    }

    private fun browseKind(): String = if (browse == Browse.CHARTS) "charts" else "playlists"

    private fun selectBrowse(next: Browse) {
        browse = next
        scrollOffset = 0
        codeFocused = false
        channel.closePlaylist()
        if (next != Browse.SEARCH) channel.refreshCatalog(browseKind())
    }

    fun draw(bounds: LayoutBounds) {
        codeRect = LayoutBounds()
        area = LayoutBounds()
        if (!channel.available) {
            codeFocused = false
            accounts.cancel()
            player.unavailable(bounds)
            return
        }
        val gap = if (bounds.width < 820f) 30f else 48f
        val left = bounds.copy(x = bounds.x + 4f, width = (bounds.width * 0.295f).coerceIn(180f, 324f))
        player.draw(left)
        val divider = left.right + gap / 2f
        ui.card(LayoutBounds(divider, bounds.y + 4f, 1f, bounds.height - 12f), Theme.SEPARATOR, 0f)
        val right = LayoutBounds(left.right + gap, bounds.y, bounds.right - left.right - gap, bounds.height)
        val tabs = listOfNotNull(Tab.QUEUE, Tab.SEARCH, Tab.HISTORY.takeIf { channel.historyAvailable },
            Tab.ACCOUNTS.takeIf { channel.accountSharing })
        if (selected !in tabs) select(Tab.QUEUE)
        if (selected == Tab.HISTORY) channel.refreshHistory()
        if (selected != Tab.SEARCH) codeFocused = false
        drawTabs(right, tabs)

        val status = when {
            selected == Tab.SEARCH && channel.searching -> "Searching..."
            selected == Tab.HISTORY && channel.historyLoading -> "Loading history..."
            channel.status == channel.requestFeedback -> ""
            channel.status in listOf("Listening to server music", "Not joined", "Joined server music", "Left server music") -> ""
            else -> channel.status
        }
        val top = right.y + 54f
        val bottom = right.bottom - if (status.isEmpty()) 5f else 26f
        val content = LayoutBounds(right.x, top, right.width, max(0f, bottom - top))
        fade = ui.approach(fade, 1f, 60f)
        ui.shifted(0f, 0f, fade) {
            if (selected == Tab.ACCOUNTS) accounts.draw(content) else drawPanel(content)
        }
        if (status.isNotEmpty()) {
            val text = I18n.message(status)
            val shown = ui.trim(text, right.width, 11f)
            ui.text(shown, right.x, right.bottom - 17f, 11f, Theme.TEXT_SECONDARY)
            if (shown != text) ui.tooltip(right.copy(y = bottom, height = 26f), ui.trim(text, ui.lw - 40f, 10f))
        }
    }

    private fun drawTabs(b: LayoutBounds, tabs: List<Tab>) {
        val width = min(190f, b.width / tabs.size)
        val target = tabs.indexOf(selected).toFloat()
        indicator = if (screen.reducedChannelMotion) target else ui.approach(indicator, target, 68f)
        ui.card(LayoutBounds(b.x, b.y + 37f, b.width, 1f), Theme.SEPARATOR, 0f)
        for ((index, tab) in tabs.withIndex()) {
            val button = LayoutBounds(b.x + index * width, b.y, width, 37f)
            val color = if (tab == selected || ui.hover(button)) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY
            ui.channelText(button.expand(-3f, 0f), I18n.text(tab.title), b.y + 10f, 13f, color, Theme.FONT_SEMIBOLD)
            ui.hits += button to { select(tab) }
        }
        ui.card(LayoutBounds(b.x + (indicator + 0.5f) * width - 14f, b.y + 35.5f, 28f, 3f), RED, 1.5f)
    }

    private fun drawSearch(b: LayoutBounds): Float {
        val width = min(94f, b.width * 0.21f)
        val sourceBar = LayoutBounds(b.x, b.y, width * channel.sources.size, 34f)
        ui.card(sourceBar, Theme.CARD, 8f)
        val index = channel.sources.indexOf(channel.searchSource).coerceAtLeast(0).toFloat()
        val pos = if (screen.reducedChannelMotion) index else sourcePosition.tick(index)
        Theme.drawSelection(ui.ctx, LayoutBounds(sourceBar.x + width * pos, sourceBar.y, width, 34f).expand(-3f, -3f), 6f)
        channel.sources.forEachIndexed { i, source ->
            val button = sourceBar.copy(x = sourceBar.x + i * width, width = width)
            val color = if (source == channel.searchSource || ui.hover(button)) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY
            ui.channelText(button, I18n.text(source.label), button.y + 12f, 12f, color, Theme.FONT_MEDIUM)
            ui.hits += button to {
                if (channel.searchSource != source) {
                    channel.selectSearchSource(source)
                    submitted = ""
                    scrollOffset = 0
                    if (channel.catalogAvailable && browse != Browse.SEARCH) channel.refreshCatalog(browseKind())
                }
                codeFocused = true
            }
        }
        val narrow = b.width < 420f
        val x = if (narrow) b.x else sourceBar.right + 12f
        val y = if (narrow) b.y + 42f else b.y
        val input = LayoutBounds(x, y, b.right - x - 82f, 34f)
        codeRect = input
        ui.ctx.drawShape(input, ShapeStyle(Theme.CARD, 8f, 1f, if (codeFocused) RED else Theme.PANEL_BORDER))
        val ink = if (codeFocused) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY
        ui.ctx.drawShape(LayoutBounds(x + 12f, y + 10f, 11f, 11f), ShapeStyle(Color.TRANSPARENT, 5.5f, 1.6f, ink))
        ui.line(x + 21f, y + 19f, x + 25f, y + 23f, 1.6f, ink)
        val maxW = input.width - 48f
        val placeholder = I18n.text(if (channel.catalogAvailable && browse != Browse.SEARCH) "Paste playlist link or ID..." else "Search songs...")
        val text = if (query.isEmpty()) ui.trim(placeholder, maxW, 12f) else {
            var start = 0
            while (start < query.length && ui.width(query.substring(start), 12f) > maxW) start++
            query.substring(start)
        }
        ui.text(text, x + 34f, y + 12f, 12f, if (query.isEmpty()) Theme.TEXT_SECONDARY else Theme.TEXT_PRIMARY)
        if (codeFocused && caretVisible()) {
            val caret = x + 33f + if (query.isEmpty()) 0f else ui.width(text, 12f) + 2f
            ui.card(LayoutBounds(caret, y + 9f, 1.5f, 16f), RED, 0.75f)
        }
        ui.hits += input to { codeFocused = true }
        val go = LayoutBounds(b.right - 72f, y, 72f, 34f)
        if (query.isNotBlank()) ui.channelButton(go, I18n.text("Search"), Theme.TEXT_PRIMARY, Theme.PANEL_WINDOW) { submitSearch() }
        else {
            ui.card(go, Theme.CARD, 17f)
            ui.channelText(go, I18n.text("Search"), y + 12f, 12f, Theme.TEXT_SECONDARY, Theme.FONT_SEMIBOLD)
        }
        var bottom = input.bottom
        if (channel.catalogAvailable) {
            val modes = listOf(Browse.SEARCH to "Search", Browse.CHARTS to "Charts", Browse.PLAYLISTS to "Playlists")
            val modeBar = LayoutBounds(b.x, bottom + 10f, min(288f, b.width), 28f)
            ui.card(modeBar, Theme.CARD, 14f)
            val selectedIndex = modes.indexOfFirst { it.first == browse }.coerceAtLeast(0)
            val segW = modeBar.width / modes.size
            Theme.drawSelection(ui.ctx, LayoutBounds(modeBar.x + segW * selectedIndex + 2f, modeBar.y + 2f, segW - 4f, 24f), 12f)
            modes.forEachIndexed { i, (mode, label) ->
                val cell = LayoutBounds(modeBar.x + i * segW, modeBar.y, segW, modeBar.height)
                val color = if (mode == browse || ui.hover(cell)) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY
                ui.channelText(cell, I18n.text(label), modeBar.y + 8f, 11f, color, Theme.FONT_SEMIBOLD)
                ui.hits += cell to { selectBrowse(mode) }
            }
            bottom = modeBar.bottom
        }
        return bottom + 12f
    }

    private fun drawPanel(b: LayoutBounds) {
        val search = selected == Tab.SEARCH
        val history = selected == Tab.HISTORY
        val top = if (search) drawSearch(b) else b.y
        if (search && channel.catalogAvailable && (channel.playlistView != null || channel.playlistLoading)) {
            drawPlaylist(b, top)
            return
        }
        val catalog = search && channel.catalogAvailable && browse != Browse.SEARCH
        if (catalog) channel.ensureCatalog(browseKind())
        val count = when {
            catalog -> channel.catalogItems.size
            search -> channel.searchResults.size
            history -> channel.history.size
            else -> channel.queue.size
        }
        val page = when {
            catalog -> channel.catalogPage
            search -> channel.searchPage
            history -> channel.historyPage
            else -> channel.queuePage
        }
        val total = if (history) channel.historyTotal else channel.queueTotal
        val hasNext = when {
            catalog -> channel.catalogHasNext
            search -> channel.searchHasNext
            history -> (page + 1) * MusicProtocol.PAGE_SIZE < total
            else -> channel.queueHasNext
        }
        val footer = count > 0 || page > 0 || hasNext
        area = LayoutBounds(b.x, top, b.width, max(0f, b.bottom - top - if (footer) 39f else 0f))
        val rowH = if (area.height < 265f) 46f else 52f
        val rows = (area.height / rowH).toInt()
        scrollOffset = scrollOffset.coerceIn(0, max(0, count - rows))
        if (count == 0) drawEmpty(area)
        val scrollable = count > rows && rows > 0
        for (index in scrollOffset until min(count, scrollOffset + rows)) {
            val row = LayoutBounds(area.x, area.y + (index - scrollOffset) * rowH, area.width - if (scrollable) 8f else 0f, rowH - 2f)
            if (catalog) drawCatalogRow(row, index) else drawRow(row, index)
        }
        if (scrollable) {
            val height = area.height * rows / count
            val y = area.y + (area.height - height) * scrollOffset / (count - rows)
            ui.card(LayoutBounds(area.right - 3f, y, 3f, height), Theme.SWITCH_OFF, 1.5f)
        }
        if (footer) drawPaging(b, page, total, hasNext, catalog)
    }

    private fun drawCatalogRow(row: LayoutBounds, index: Int) {
        val item = channel.catalogItems[index]
        if (ui.hover(row)) ui.card(row, Theme.CARD, 8f)
        val cy = row.y + row.height / 2f
        val size = row.height - 10f
        val image = LayoutBounds(row.x + 5f, row.y + 5f, size, size)
        val art = CoverCache.rounded("catalog:${channel.catalogSource}:${item.id}", item.coverUrl, 0.14f)
        if (art != null) ui.ctx.drawImage(image, art) else {
            ui.card(image, Theme.CARD_HOVER, 8f)
            ui.icon("♫", image.x + size / 2f, cy, 14f, Theme.TEXT_SECONDARY)
        }
        val x = image.right + 12f
        val arrow = LayoutBounds(row.right - 34f, cy - 15f, 30f, 30f)
        val available = arrow.x - x - 8f
        ui.text(ui.trim(item.name, available, 13f, Theme.FONT_SEMIBOLD), x, cy - 14f, 13f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        val detail = listOfNotNull(item.group.takeIf { it.isNotBlank() },
            if (item.trackCount > 0) I18n.format("%d songs", item.trackCount) else null).joinToString(" · ")
        ui.text(ui.trim(detail, available, 11f), x, cy + 5f, 11f, Theme.TEXT_SECONDARY)
        val cx = arrow.x + 15f
        ui.line(cx - 2.5f, cy - 5f, cx + 2.5f, cy, 1.6f, if (ui.hover(row)) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY)
        ui.line(cx - 2.5f, cy + 5f, cx + 2.5f, cy, 1.6f, if (ui.hover(row)) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY)
        ui.tooltip(row, I18n.text("Open playlist"))
        ui.hits += row to {
            scrollOffset = 0
            channel.openPlaylist(browseKind(), item.id, channel.searchSource)
        }
    }

    private fun drawPlaylist(b: LayoutBounds, top: Float) {
        val view = channel.playlistView
        if (view == null) {
            val loading = LayoutBounds(b.x, top, b.width, max(0f, b.bottom - top))
            if (channel.playlistLoading) channelEmpty(loading, I18n.text("Loading playlist..."))
            return
        }
        val header = LayoutBounds(b.x, top, b.width, 52f)
        val back = LayoutBounds(header.x, header.y + 8f, 58f, 32f)
        ui.channelButton(back, I18n.text("Back"), Theme.CARD) { channel.closePlaylist(); scrollOffset = 0 }
        val cover = LayoutBounds(back.right + 8f, header.y + 4f, 44f, 44f)
        val art = CoverCache.rounded("pl:${view.source}:${view.kind}:${view.id}", view.coverUrl, 0.14f)
        if (art != null) ui.ctx.drawImage(cover, art) else {
            ui.card(cover, Theme.CARD_HOVER, 8f)
            ui.icon("♫", cover.x + 22f, cover.y + 22f, 16f, Theme.TEXT_SECONDARY)
        }
        val batchW = if (channel.batchRequestAvailable) 104f else 0f
        val add = LayoutBounds(header.right - batchW, header.y + 10f, batchW, 32f)
        val textX = cover.right + 10f
        val textRight = if (batchW > 0f) add.x - 8f else header.right
        val textW = max(0f, textRight - textX)
        val title = view.name.ifBlank { I18n.text("Playlist") }
        val shownTitle = ui.trim(title, textW, 13f, Theme.FONT_SEMIBOLD)
        ui.text(shownTitle, textX, header.y + 5f, 13f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        if (shownTitle != title) ui.tooltip(LayoutBounds(textX, header.y, textW, 22f), title)
        val source = I18n.text(if (view.source == "qq") "QQ Music" else "NetEase")
        val count = if (view.trackCount > 0) view.trackCount else view.tracks.size
        val sub = source + " · " + I18n.format("%d songs", count)
        ui.text(ui.trim(sub, textW, 11f), textX, header.y + 27f, 11f, Theme.TEXT_SECONDARY)
        if (batchW > 0f) {
            val enabled = channel.joined && channel.canRequest && !channel.requestingSong && !channel.playlistLoading
            val label = if (channel.batchRequesting) I18n.text("Adding...") else I18n.text("Add all")
            ui.channelButton(add, label, if (enabled) Theme.CARD_HOVER else Theme.CARD,
                if (enabled) Theme.TEXT_PRIMARY else Theme.TEXT_SECONDARY) {
                if (enabled) channel.requestBatch()
            }
            ui.tooltip(add, I18n.format("Add up to %d songs to the queue", channel.batchLimit))
        }
        val headerBottom = header.bottom + 6f
        val footer = view.tracks.isNotEmpty() || view.page > 0 || view.hasNext
        val listArea = LayoutBounds(b.x, headerBottom, b.width, max(0f, b.bottom - headerBottom - if (footer) 39f else 0f))
        val rowH = if (listArea.height < 220f) 46f else 52f
        val rows = (listArea.height / rowH).toInt()
        val countTracks = view.tracks.size
        scrollOffset = scrollOffset.coerceIn(0, max(0, countTracks - rows))
        if (countTracks == 0) {
            val label = if (channel.playlistLoading) I18n.text("Loading...") else I18n.text("No songs in this playlist")
            channelEmpty(listArea, label)
        } else {
            val scrollable = countTracks > rows && rows > 0
            for (index in scrollOffset until min(countTracks, scrollOffset + rows)) {
                val row = LayoutBounds(listArea.x, listArea.y + (index - scrollOffset) * rowH, listArea.width - if (scrollable) 8f else 0f, rowH - 2f)
                val track = view.tracks[index]
                drawTrackRow(row, track, "", null, channel.joined && channel.canRequest && !channel.playlistLoading,
                    false, I18n.text("Add to server queue")) { channel.requestSong(track) }
            }
            if (scrollable) {
                val height = listArea.height * rows / countTracks
                val y = listArea.y + (listArea.height - height) * scrollOffset / (countTracks - rows)
                ui.card(LayoutBounds(listArea.right - 3f, y, 3f, height), Theme.SWITCH_OFF, 1.5f)
            }
        }
        if (footer) drawPlaylistPaging(b, view)
    }

    private fun channelEmpty(b: LayoutBounds, label: String) {
        if (b.height < 32f) return
        ui.channelText(b, label, b.y + b.height / 2f - 8f, 13f, Theme.TEXT_SECONDARY, Theme.FONT_SEMIBOLD)
    }

    private fun drawRow(row: LayoutBounds, index: Int) {
        val history = selected == Tab.HISTORY
        val queue = selected == Tab.QUEUE
        val track = when {
            queue -> channel.queue[index].track
            history -> channel.history[index].track
            else -> channel.searchResults[index]
        }
        val by = when {
            queue -> channel.queue[index].requesterName
            history -> channel.history[index].let { if (it.automatic) I18n.text("Autoplay") else it.requesterName }
            else -> ""
        }
        val wait = if (queue) channel.queueWaitMs(index)?.let {
            I18n.format(if (channel.channelPaused) "After resume ~%s" else "In ~%s", MusicProtocol.formatWait(it))
        } else null
        val canAct = channel.joined && (!history || channel.historyCurrent) &&
            if (queue) channel.queue[index].requesterId == channel.playerId else channel.canRequest
        val entry = if (queue) channel.queue[index].entryId else null
        val action: (() -> Unit)? = when {
            entry != null -> ({ channel.withdraw(entry) })
            history -> if (channel.historyCurrent && channel.history.getOrNull(index)?.track === track) ({ channel.requestSong(track) }) else null
            else -> ({ channel.requestSong(track) })
        }
        val tooltip = I18n.text(when { queue -> "Withdraw song"; history -> "Request again"; else -> "Add to server queue" })
        drawTrackRow(row, track, by, wait, canAct && action != null, queue, tooltip, action)
    }

    private fun drawTrackRow(row: LayoutBounds, track: MusicProtocol.Track, by: String, wait: String?, canAct: Boolean,
                             withdraw: Boolean, tooltip: String, action: (() -> Unit)?) {
        if (ui.hover(row)) ui.card(row, Theme.CARD, 8f)
        val cy = row.y + row.height / 2f
        val size = row.height - 10f
        val image = LayoutBounds(row.x + 5f, row.y + 5f, size, size)
        val art = CoverCache.trackRounded(channel.toTrack(track), 0.14f)
        if (art != null) ui.ctx.drawImage(image, art) else ui.channelArtwork(image, disc = true)
        val source = I18n.text(if (track.ref().source == "qq") "QQ Music" else "NetEase")
        val detail = listOf(source, by, track.artists.joinToString(" / ")).filter { it.isNotEmpty() }.joinToString(" · ")
        val right = row.right - 48f
        val duration = fmtTime(track.durationMs)
        val x = image.right + 12f
        val available = right - x - 12f
        val w = ui.width(duration, 11f)
        val waitWidth = wait?.let { ui.width(it, 11f) } ?: 0f
        ui.text(ui.trim(track.name, available - w, 13f, Theme.FONT_SEMIBOLD), x, cy - 14f, 13f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        ui.text(ui.trim(detail, available - waitWidth, 11f), x, cy + 5f, 11f, Theme.TEXT_SECONDARY)
        ui.text(duration, right - w, cy - if (wait == null) 5f else 14f, 11f, Theme.TEXT_SECONDARY)
        if (wait != null) ui.text(wait, right - waitWidth, cy + 5f, 11f, Theme.TEXT_SECONDARY)
        if (!canAct || action == null) return
        val hit = LayoutBounds(row.right - 36f, cy - 15f, 30f, 30f)
        val cx = hit.x + 15f
        val r = if (withdraw) 4f else 5.5f
        val color = if (ui.hover(hit)) RED else Theme.TEXT_PRIMARY
        ui.card(hit, if (ui.hover(hit)) Theme.PANEL_SELECTION else Theme.CARD, 15f)
        ui.line(cx - r, cy - if (withdraw) r else 0f, cx + r, cy + if (withdraw) r else 0f, 1.8f, color)
        ui.line(cx + if (withdraw) r else 0f, cy - r, cx - if (withdraw) r else 0f, cy + r, 1.8f, color)
        ui.tooltip(hit, tooltip)
        ui.hits += hit to action
    }

    private fun drawPaging(b: LayoutBounds, page: Int, total: Int, hasNext: Boolean, catalog: Boolean = false) {
        val history = selected == Tab.HISTORY
        val search = selected == Tab.SEARCH
        val enabled = when {
            catalog -> !channel.catalogLoading
            history -> channel.historyCurrent
            search -> !channel.searching
            else -> true
        }
        val y = b.bottom - 30f
        ui.card(LayoutBounds(b.x, y - 6f, b.width, 1f), Theme.SEPARATOR, 0f)
        val label = I18n.format("Page %d", page + 1) + if (search) "" else " · " + I18n.format("%d songs", total)
        ui.text(label, b.x + 5f, y + 11f, 11f, Theme.TEXT_SECONDARY)
        if (page == 0 && !hasNext) return
        pageArrows(b, y, page > 0, hasNext, enabled) { dir ->
            scrollOffset = 0
            when {
                catalog -> channel.catalogPage(browseKind(), page + dir)
                search -> channel.searchPage(page + dir)
                history -> channel.requestHistory(page + dir)
                else -> channel.requestQueue(page + dir)
            }
        }
    }

    private fun drawPlaylistPaging(b: LayoutBounds, view: ServerMusic.PlaylistPage) {
        val y = b.bottom - 30f
        ui.card(LayoutBounds(b.x, y - 6f, b.width, 1f), Theme.SEPARATOR, 0f)
        val count = if (view.trackCount > 0) view.trackCount else view.tracks.size
        val label = I18n.format("Page %d", view.page + 1) + " · " + I18n.format("%d songs", count)
        ui.text(label, b.x + 5f, y + 11f, 11f, Theme.TEXT_SECONDARY)
        if (view.page == 0 && !view.hasNext) return
        pageArrows(b, y, view.page > 0, view.hasNext, !channel.playlistLoading) { dir ->
            scrollOffset = 0
            channel.playlistPage(view.page + dir)
        }
    }

    private fun pageArrows(b: LayoutBounds, y: Float, hasPrevious: Boolean, hasNext: Boolean, enabled: Boolean, go: (Int) -> Unit) {
        for (dir in listOf(-1, 1)) {
            val button = LayoutBounds(b.right - if (dir < 0) 68f else 30f, y, 30f, 30f)
            val active = enabled && if (dir < 0) hasPrevious else hasNext
            val color = if (active) Theme.TEXT_PRIMARY else Theme.ICON_DISABLED
            val x = button.x + 15f
            if (active && ui.hover(button)) ui.card(button, Theme.CARD_HOVER, 15f)
            ui.line(x - 2f * dir, y + 10f, x + 3f * dir, y + 15f, 1.8f, color)
            ui.line(x - 2f * dir, y + 20f, x + 3f * dir, y + 15f, 1.8f, color)
            if (active) {
                ui.tooltip(button, I18n.text(if (dir < 0) "Previous page" else "Next page"))
                ui.hits += button to { go(dir) }
            }
        }
    }

    private fun drawEmpty(b: LayoutBounds) {
        if (b.height < 32f) return
        val search = selected == Tab.SEARCH
        val catalog = search && channel.catalogAvailable && browse != Browse.SEARCH
        val label = when {
            catalog -> when {
                channel.catalogLoading -> I18n.text("Loading...")
                browse == Browse.CHARTS -> I18n.text("No charts available")
                else -> I18n.text("No playlists")
            }
            search -> when {
                channel.searching -> ""
                submitted.isEmpty() -> I18n.text("Search by song or artist")
                else -> I18n.format("No songs match \"%s\"", submitted)
            }
            selected == Tab.HISTORY -> if (channel.historyLoading) "" else I18n.text("No play history yet")
            else -> I18n.text("Nothing in the queue yet")
        }
        val action = selected != Tab.SEARCH && label.isNotEmpty() && b.height >= 135f
        val cx = b.x + b.width / 2f
        val y = b.y + b.height / 2f - if (action) 12f else 0f
        if (b.height >= 120f) {
            val heights = intArrayOf(4, 7, 15, 8, 21, 33, 17, 25, 46, 30, 14, 24, 10, 17, 9, 5, 3)
            for ((i, h) in heights.withIndex()) {
                val color = mixColor(Theme.ICON_DISABLED, RED, (h / 38f).coerceAtMost(1f))
                ui.card(LayoutBounds(cx + (i - 8) * 6f - 2f, y - 28f - h / 2f, 4f, h.toFloat()), color, 2f)
            }
        }
        ui.channelText(b, label, if (b.height >= 120f) y + 13f else y - 6f, 15f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        if (action) ui.channelButton(LayoutBounds(cx - 70f, y + 46f, 140f, 32f), I18n.text("Request a song"),
            Theme.TEXT_PRIMARY, Theme.PANEL_WINDOW) { select(Tab.SEARCH) }
    }

    fun scroll(wheel: Int) { scrollOffset += if (wheel > 0) -3 else 3 }
    private fun submitSearch() {
        if (query.isBlank()) return
        codeFocused = false
        scrollOffset = 0
        submitted = query.trim()
        if (channel.catalogAvailable) {
            val ref = PlaylistLinks.parse(submitted, channel.searchSource, if (browse == Browse.CHARTS) "charts" else "playlists")
            if (ref != null) {
                browse = if (ref.kind == "charts") Browse.CHARTS else Browse.PLAYLISTS
                channel.openPlaylist(ref.kind, ref.id, ref.source)
                return
            }
            if (browse != Browse.SEARCH) {
                browse = Browse.SEARCH
                channel.closePlaylist()
            }
        }
        channel.search(submitted)
    }

    fun keyTyped(typedChar: Char, keyCode: Int): Boolean {
        if (!codeFocused) return false
        when {
            keyCode == Keys.ESCAPE -> codeFocused = false
            keyCode == Keys.RETURN || keyCode == Keys.NUMPADENTER -> submitSearch()
            keyCode == Keys.BACK -> if (query.isNotEmpty()) query = query.dropLast(1)
            DangoClient.platform.ctrlDown && keyCode == Keys.V -> query = (query + DangoClient.platform.clipboard.replace('\n', ' ').replace('\r', ' ')).take(120)
            DangoClient.platform.ctrlDown && keyCode == Keys.A -> query = ""
            Keys.isAllowedChar(typedChar) -> query = (query + typedChar).take(120)
        }
        return true
    }
}
