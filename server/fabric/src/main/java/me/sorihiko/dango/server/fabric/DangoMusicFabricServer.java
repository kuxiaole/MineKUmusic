package me.sorihiko.dango.server.fabric;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import me.sorihiko.dango.server.ChannelMusicProvider;
import me.sorihiko.dango.server.EconomyService;
import me.sorihiko.dango.server.MusicChat;
import me.sorihiko.dango.server.MusicCommands;
import me.sorihiko.dango.server.MusicMessages;
import me.sorihiko.dango.server.MusicServer;
import me.sorihiko.dango.server.ServerConfig;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.kyori.adventure.text.Component;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Standalone Fabric server host for the shared MineKUmusic queue core.
 * Mirrors the Paper/Folia adapter: the queue, accounts and chat commands live in {@code server/core}.
 */
public final class DangoMusicFabricServer implements ModInitializer, MusicServer.Endpoint {
    private static final Logger LOGGER = LoggerFactory.getLogger("MineKUmusic");
    private static final UUID CONSOLE = MusicServer.console().id();
    private static final String[] ALIASES = {"minekumusic", "music", "kum"};

    private final Map<UUID, ServerPlayer> players = new ConcurrentHashMap<>();
    private volatile MusicServer music;
    private volatile MusicMessages language = MusicMessages.defaults();
    private volatile ServerConfig config;
    private volatile MinecraftServer server;
    private volatile PermissionSource luckPerms;
    private final SuggestionProvider<CommandSourceStack> suggestionProvider =
            SuggestionProviders.serverOnly((server, context, builder) -> suggest(context, builder));

    private MusicMessages messages() {
        MusicServer current = music;
        return current == null ? language : current.messages();
    }

    @Override public void onInitialize() {
        if (FabricLoader.getInstance().isModLoaded("luckperms")) {
            try {
                luckPerms = LuckPermsHook.create();
                LOGGER.info("LuckPerms integration enabled");
            } catch (Throwable error) {
                LOGGER.warn("Could not hook into LuckPerms; falling back to OP permissions", error);
            }
        }

        PayloadTypeRegistry.clientboundPlay().register(ServerMusicPayload.TYPE, ServerMusicPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(ServerMusicPayload.TYPE, ServerMusicPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(ServerMusicPayload.TYPE, (payload, context) ->
                context.server().execute(() -> receive(context.player(), payload.bytes())));

        ServerLifecycleEvents.SERVER_STARTING.register(this::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::stop);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, srv) -> players.put(handler.player.getUUID(), handler.player));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, srv) -> {
            UUID id = handler.player.getUUID();
            players.remove(id);
            MusicServer current = music;
            if (current != null) current.disconnect(id);
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            for (String alias : ALIASES) dispatcher.register(command(alias));
        });
    }

    private void start(MinecraftServer srv) {
        try {
            server = srv;
            Path directory = FabricLoader.getInstance().getConfigDir().resolve("minekumusic");
            LOGGER.info("Music data directory: {}", directory);
            ServerConfig raw = ServerConfig.load(directory);
            if (raw.requestFeeEnabled() || raw.economyBridgeOnly()) {
                LOGGER.warn("The standalone Fabric server has no economy provider. request-fee-enabled and economy-bridge-only are ignored; song requests stay free.");
                // Re-run with the free-only mode so example cookie files are created as well.
                ServerConfig.load(directory, null, false);
            }
            config = raw.withoutPaidRequests();
            language = MusicMessages.load(directory);
            music = new MusicServer(directory, config, new ChannelMusicProvider(directory), this, EconomyService.UNAVAILABLE, language, false);
            LOGGER.info("MineKUmusic Fabric server started (Minecraft 26.4.1, Java 25)");
        } catch (Throwable error) {
            LOGGER.error("Could not start MineKUmusic", error);
            MusicServer current = music;
            music = null;
            if (current != null) current.close();
        }
    }

    private void stop(MinecraftServer srv) {
        MusicServer current = music;
        music = null;
        if (current != null) {
            current.close();
            try { current.termination().toCompletableFuture().get(5, TimeUnit.SECONDS); }
            catch (Exception ignored) { /* best effort flush */ }
        }
        players.clear();
        server = null;
    }

    private void receive(ServerPlayer player, byte[] bytes) {
        MusicServer current = music;
        if (current == null || player == null || bytes == null || bytes.length == 0) return;
        players.put(player.getUUID(), player);
        current.receive(peer(player), bytes);
    }

    // ---------------------------------------------------------------- commands

    private LiteralArgumentBuilder<CommandSourceStack> command(String name) {
        return Commands.literal(name)
                .executes(context -> execute(context, new String[0]))
                .then(Commands.argument("args", StringArgument.greedyString())
                        .suggests(suggestionProvider)
                        .executes(context -> execute(context, parseArguments(StringArgument.getString(context, "args")))));
    }

    private int execute(CommandContext<CommandSourceStack> context, String[] args) {
        MusicServer current = music;
        if (current == null) {
            context.getSource().sendFailure(VanillaChat.convert(MusicMessages.defaults().render("command.not-ready")));
            return 0;
        }
        CommandSourceStack source = context.getSource();
        ServerPlayer player = source.getPlayer();
        if (player != null) current.command(peer(player), args, MusicCommands.Mode.FABRIC);
        else current.command(MusicServer.console(), args, MusicCommands.Mode.FABRIC);
        return 1;
    }

    private CompletableFuture<Suggestions> suggest(CommandContext<? extends SuggestionContext> context, SuggestionsBuilder builder) {
        MusicServer current = music;
        if (current == null) return builder.buildFuture();
        SuggestionContext source = context.getSource();
        MusicServer.Peer peer = source.entity() instanceof ServerPlayer player ? peer(player) : MusicServer.console();
        String[] args = parseSuggestionArguments(builder.getRemaining());
        for (String option : current.suggest(peer, args, MusicCommands.Mode.FABRIC)) builder.suggest(option);
        return builder.buildFuture();
    }

    static String[] parseArguments(String input) {
        if (input == null) return new String[0];
        String text = input.strip();
        return text.isEmpty() ? new String[0] : text.split("\\s+");
    }

    /** Keeps a trailing empty argument so suggestions know the player is starting the next word. */
    static String[] parseSuggestionArguments(String input) {
        if (input == null) return new String[0];
        String text = input.stripLeading();
        if (text.isEmpty()) return new String[0];
        boolean trailingSpace = Character.isWhitespace(text.charAt(text.length() - 1));
        String[] parts = text.stripTrailing().split("\\s+");
        if (!trailingSpace) return parts;
        String[] extended = Arrays.copyOf(parts, parts.length + 1);
        extended[parts.length] = "";
        return extended;
    }

    // -------------------------------------------------------------- permissions

    private MusicServer.Peer peer(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        return player == null ? MusicServer.console() : peer(player);
    }

    private MusicServer.Peer peer(ServerPlayer player) {
        UUID id = player.getUUID();
        String name = player.getScoreboardName();
        ServerConfig current = config;
        int opLevel = current == null ? 2 : current.adminOpLevel();
        boolean adminOp = hasOpLevel(player, opLevel);
        boolean use = true, request = true, vote = true, admin = adminOp;
        PermissionSource source = luckPerms;
        if (source != null) {
            use = resolve(source, id, "dangomusic.use", true);
            request = resolve(source, id, "dangomusic.request", true);
            vote = resolve(source, id, "dangomusic.vote", true);
            admin = resolve(source, id, "dangomusic.admin", adminOp);
        }
        return new MusicServer.Peer(id, name, use, request, vote, admin);
    }

    private static boolean resolve(PermissionSource source, UUID player, String node, boolean fallback) {
        try {
            Boolean value = source.check(player, node);
            return value == null ? fallback : value;
        } catch (Throwable error) {
            return fallback;
        }
    }

    private static boolean hasOpLevel(ServerPlayer player, int level) {
        return switch (Math.max(1, Math.min(4, level))) {
            case 1 -> player.permissions().hasPermission(Permissions.COMMANDS_MODERATOR);
            case 2 -> player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
            case 3 -> player.permissions().hasPermission(Permissions.COMMANDS_ADMIN);
            default -> player.permissions().hasPermission(Permissions.COMMANDS_OWNER);
        };
    }

    // ---------------------------------------------------------------- endpoint

    private void runOnServer(Runnable task) {
        MinecraftServer srv = server;
        if (srv == null || !srv.isRunning()) return;
        try {
            srv.execute(() -> {
                if (server != null) task.run();
            });
        } catch (RuntimeException ignored) { /* server is shutting down */ }
    }

    @Override public void send(UUID id, List<byte[]> frames) {
        if (frames == null || frames.isEmpty()) return;
        List<byte[]> copy = List.copyOf(frames);
        runOnServer(() -> {
            ServerPlayer player = players.get(id);
            if (player == null || player.isRemoved()) return;
            if (!ServerPlayNetworking.canSend(player, ServerMusicPayload.TYPE)) return;
            for (byte[] frame : copy) {
                try {
                    ServerPlayNetworking.send(player, new ServerMusicPayload(frame));
                } catch (RuntimeException error) {
                    log("Could not send music data to " + player.getScoreboardName(), error);
                    break;
                }
            }
        });
    }

    @Override public void tell(UUID id, String text) {
        notice(id, messages().translated(text, true));
    }

    @Override public void notice(UUID id, Component content) {
        chat(id, List.of(MusicChat.notice(messages(), content)));
    }

    @Override public void chat(UUID id, List<Component> lines) {
        List<Component> copy = List.copyOf(lines);
        if (CONSOLE.equals(id)) {
            copy.forEach(line -> LOGGER.info(MusicChat.plain(line)));
            return;
        }
        List<net.minecraft.network.chat.Component> converted = new ArrayList<>(copy.size());
        for (Component line : copy) converted.add(VanillaChat.convert(line));
        runOnServer(() -> {
            ServerPlayer player = players.get(id);
            if (player == null || player.isRemoved()) return;
            for (net.minecraft.network.chat.Component line : converted) player.sendSystemMessage(line);
        });
    }

    @Override public void announce(Component content) {
        if (music == null) return;
        net.minecraft.network.chat.Component line = VanillaChat.convert(content);
        runOnServer(() -> {
            for (ServerPlayer player : players.values()) {
                if (!player.isRemoved()) player.sendSystemMessage(line);
            }
        });
    }

    @Override public void votePrompt(UUID id, String text, String command) {
        votePrompt(id, messages().render("notice.text", "text", text), command);
    }

    @Override public void votePrompt(UUID id, Component text, String command) {
        chat(id, List.of(MusicChat.vote(messages(), text, command)));
    }

    @Override public void log(String message, Throwable error) {
        LOGGER.warn(message, error);
    }
}
