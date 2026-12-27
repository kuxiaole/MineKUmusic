package me.sorihiko.dango.server.fabric;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import java.net.URI;

/** Converts Adventure components rendered by the shared core into vanilla chat components. */
final class VanillaChat {
    private VanillaChat() {}

    static net.minecraft.network.chat.Component convert(Component source) {
        if (source == null) return net.minecraft.network.chat.Component.empty();
        if (!(source instanceof TextComponent text)) {
            return net.minecraft.network.chat.Component.literal(PlainTextComponentSerializer.plainText().serialize(source))
                    .setStyle(convertStyle(source.style()));
        }
        net.minecraft.network.chat.MutableComponent result = net.minecraft.network.chat.Component.literal(text.content());
        result.setStyle(convertStyle(source.style()));
        for (Component child : source.children()) result.append(convert(child));
        return result;
    }

    private static net.minecraft.network.chat.Style convertStyle(Style style) {
        net.minecraft.network.chat.Style result = net.minecraft.network.chat.Style.EMPTY;
        if (style == null) return result;
        if (style.color() != null) result = result.withColor(net.minecraft.network.chat.TextColor.fromRgb(style.color().value()));
        result = result.withBold(state(style, TextDecoration.BOLD));
        result = result.withItalic(state(style, TextDecoration.ITALIC));
        result = result.withUnderlined(state(style, TextDecoration.UNDERLINED));
        result = result.withStrikethrough(state(style, TextDecoration.STRIKETHROUGH));
        result = result.withObfuscated(state(style, TextDecoration.OBFUSCATED));
        net.minecraft.network.chat.ClickEvent click = convertClick(style.clickEvent());
        if (click != null) result = result.withClickEvent(click);
        net.minecraft.network.chat.HoverEvent hover = convertHover(style.hoverEvent());
        if (hover != null) result = result.withHoverEvent(hover);
        return result;
    }

    private static Boolean state(Style style, TextDecoration decoration) {
        return switch (style.decoration(decoration)) {
            case TRUE -> Boolean.TRUE;
            case FALSE -> Boolean.FALSE;
            case NOT_SET -> null;
        };
    }

    private static net.minecraft.network.chat.ClickEvent convertClick(ClickEvent<?> event) {
        if (event == null || !(event.payload() instanceof ClickEvent.Payload.Text payload)) return null;
        String value = payload.value();
        ClickEvent.Action<?> action = event.action();
        if (action == ClickEvent.Action.RUN_COMMAND) return new net.minecraft.network.chat.ClickEvent.RunCommand(value);
        if (action == ClickEvent.Action.SUGGEST_COMMAND) return new net.minecraft.network.chat.ClickEvent.SuggestCommand(value);
        if (action == ClickEvent.Action.COPY_TO_CLIPBOARD) return new net.minecraft.network.chat.ClickEvent.CopyToClipboard(value);
        if (action == ClickEvent.Action.OPEN_URL) {
            try { return new net.minecraft.network.chat.ClickEvent.OpenUrl(URI.create(value)); }
            catch (IllegalArgumentException invalid) { return null; }
        }
        return null;
    }

    private static net.minecraft.network.chat.HoverEvent convertHover(HoverEvent<?> event) {
        if (event == null) return null;
        if (event.value() instanceof Component text) return new net.minecraft.network.chat.HoverEvent.ShowText(convert(text));
        return null;
    }
}
