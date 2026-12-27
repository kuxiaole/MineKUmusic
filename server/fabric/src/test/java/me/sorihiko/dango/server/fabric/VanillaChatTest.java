package me.sorihiko.dango.server.fabric;

import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.server.MusicChat;
import me.sorihiko.dango.server.MusicMessages;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.junit.jupiter.api.Test;

import java.util.List;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VanillaChatTest {
    @Test void convertsTextStyleClickAndHover() {
        Component source = Component.text("Join ")
                .color(NamedTextColor.GOLD)
                .decorate(TextDecoration.BOLD)
                .append(Component.text("now").decorate(TextDecoration.ITALIC)
                        .clickEvent(ClickEvent.runCommand("/minekumusic join"))
                        .hoverEvent(HoverEvent.showText(Component.text("Click to join"))));
        net.minecraft.network.chat.Component converted = VanillaChat.convert(source);
        assertEquals("Join now", converted.getString());
        assertEquals(NamedTextColor.GOLD.value(), converted.getStyle().getColor().getValue());
        assertEquals(Boolean.TRUE, converted.getStyle().isBold());
        net.minecraft.network.chat.Component child = converted.getSiblings().getFirst();
        assertEquals(Boolean.TRUE, child.getStyle().isItalic());
        var click = assertInstanceOf(net.minecraft.network.chat.ClickEvent.RunCommand.class, child.getStyle().getClickEvent());
        assertEquals("/minekumusic join", click.command());
        var hover = assertInstanceOf(net.minecraft.network.chat.HoverEvent.ShowText.class, child.getStyle().getHoverEvent());
        assertEquals("Click to join", hover.value().getString());
    }

    @Test void convertsSharedChatButtonsWithSuggestAndHover() {
        Component action = MusicChat.action(MusicMessages.defaults(), Component.text("Search"), "/minekumusic search ", Component.text("Search songs"), true);
        net.minecraft.network.chat.Component converted = VanillaChat.convert(action);
        var click = assertInstanceOf(net.minecraft.network.chat.ClickEvent.SuggestCommand.class, converted.getStyle().getClickEvent());
        assertEquals("/minekumusic search ", click.command());
        var hover = assertInstanceOf(net.minecraft.network.chat.HoverEvent.ShowText.class, converted.getStyle().getHoverEvent());
        assertEquals("Search songs", hover.value().getString());
        assertEquals(MusicChat.plain(action), converted.getString());
    }

    @Test void convertsAnnouncementAndPlainComponents() {
        var track = new MusicProtocol.Track(new MusicProtocol.SongRef("netease", "42"),
                "Fixture song", List.of("Fixture artist"), 180_000, "");
        Component announcement = MusicChat.requestAnnouncement(MusicMessages.defaults(), "Fixture channel", "Tester", track);
        net.minecraft.network.chat.Component converted = VanillaChat.convert(announcement);
        assertEquals(MusicChat.plain(announcement), converted.getString());
        assertTrue(converted.getStyle().getClickEvent() != null || converted.getSiblings().stream().anyMatch(c -> c.getStyle().getClickEvent() != null));
        assertEquals("plain text", VanillaChat.convert(Component.text("plain text")).getString());
        assertEquals("", VanillaChat.convert(null).getString());
        assertNull(VanillaChat.convert(Component.text("x")).getStyle().getClickEvent());
    }

    @Test void parsesSubcommandsAndSuggestionPrefixes() {
        assertArrayEquals(new String[]{"help"}, DangoMusicFabricServer.parseArguments(" help "));
        assertArrayEquals(new String[0], DangoMusicFabricServer.parseArguments("   "));
        assertArrayEquals(new String[]{"search", "夜航"}, DangoMusicFabricServer.parseArguments("search  夜航"));
        assertArrayEquals(new String[]{"search", ""}, DangoMusicFabricServer.parseSuggestionArguments("search "));
        assertArrayEquals(new String[]{"search", "夜"}, DangoMusicFabricServer.parseSuggestionArguments("search 夜"));
        assertArrayEquals(new String[0], DangoMusicFabricServer.parseSuggestionArguments(""));
        assertArrayEquals(new String[]{"se"}, DangoMusicFabricServer.parseSuggestionArguments(" se"));
    }
}
