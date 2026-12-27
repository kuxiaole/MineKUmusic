package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.protocol.MusicProtocol.Entry;
import net.kyori.adventure.text.Component;
import me.sorihiko.dango.music.*;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.*;
import java.util.stream.Collectors;
import static me.sorihiko.dango.protocol.MusicProtocol.*;

public final class MusicServer implements AutoCloseable {
    private static final long PREFETCH_WINDOW_MS = 30_000L;
    private static final int MAX_CLIENT_BATCH = MusicProvider.MAX_PLAYLIST_BATCH;
    private static final long PREFETCH_MAX_AGE_NANOS = TimeUnit.MINUTES.toNanos(1);
    public record Peer(UUID id, String name, boolean use, boolean request, boolean vote, boolean admin) {}
    public interface Endpoint {
        void send(UUID player, List<byte[]> frames);
        void tell(UUID player, String text);
        default void notice(UUID player, Component content) { tell(player, MusicChat.plain(content)); }
        default void chat(UUID player, List<Component> lines) { lines.forEach(line -> tell(player, MusicChat.plain(line))); }
        void announce(Component content);
        void votePrompt(UUID player, String text, String command);
        default void votePrompt(UUID player, Component text, String command) { votePrompt(player, MusicChat.plain(text), command); }
        void log(String message, Throwable error);
    }
    private static final UUID CONSOLE = new UUID(0, 0);
    public static Peer console() { return new Peer(CONSOLE, "Console", true, true, true, true); }
    private final Endpoint endpoint;
    private ServerConfig config;
    private volatile MusicMessages messages;
    public MusicMessages messages() { return messages; }
    private final MusicProvider provider;
    private final boolean paidRequests;
    private final EconomyService economy;
    private final ServerLogins logins;
    private final ServerAccounts accounts;
    private final Path directory;
    private final QueueStore store;
    private final QueueEngine engine;
    private final IdlePlaylist idle = new IdlePlaylist();
    private final Map<String, SourceSample> samples = new HashMap<>();
    private record SourceSample(boolean search, boolean success, long elapsedMs, long at) {}
    private final String epoch = UUID.randomUUID().toString();
    private final ScheduledExecutorService owner = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "Dango-Queue"));
    private final ExecutorService io = Executors.newFixedThreadPool(4, r -> new Thread(r, "Dango-Provider"));
    private final ExecutorService searches = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), r -> new Thread(r, "Dango-Search"));
    private final ExecutorService disk = Executors.newSingleThreadExecutor(r -> new Thread(r, "Dango-State"));
    private final ExecutorService batches = Executors.newSingleThreadExecutor(r -> new Thread(r, "Dango-Batch"));
    private final Map<UUID, MusicProtocol.Assembler> decoders = new ConcurrentHashMap<>();
    private final MusicIngressGate ingress = new MusicIngressGate();
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Set<UUID> activeBatches = new HashSet<>();
    // Owned exclusively by the queue executor; one search per sender, expired or removed on disconnect.
    private final Map<UUID, ChatSearch> chatSearches = new HashMap<>();
    private final ArrayDeque<Request> requests = new ArrayDeque<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CompletableFuture<Void> termination = new CompletableFuture<>();
    private MusicProvider.Audio audio;
    private ResolvedAudio prefetchedAudio;
    private String prefetchedEntryId = "";
    private PrefetchRequest prefetchRequest;
    private final PrefetchRetry prefetchRetry = new PrefetchRetry();
    private String resolvingInstance = "";
    private boolean requesting;
    private boolean paying;
    private Purchase purchase;
    private ResolvedAudio purchaseAudio;
    private final LinkedHashMap<UUID, Receipt> receipts = new LinkedHashMap<>();
    private long paymentRetryAt;
    private String paymentNotice = "";
    private String paymentState = "processing";
    private long ticks, lastBroadcastRevision = -1, accountRevision;
    private boolean broadcastQueued;
    private Checkpoint lastCheckpoint;
    private long lastCheckpointPosition;
    private CompletableFuture<Void> lastWrite = CompletableFuture.completedFuture(null);
    private boolean reloading;
    private volatile MusicCommands.Snapshot commandState = MusicCommands.Snapshot.EMPTY;
    private static final class Session {
        final LinkedHashMap<String, JsonObject> results = new LinkedHashMap<>();
        final Set<String> pending = new HashSet<>();
        long window; int messages;
        Quote quote;
        boolean greeted, chatJoin, openMenu, multiSource, serverLogin, accountSharing, compactSnapshots, paymentStatus;
        long accountsSent = -1;
        Peer peer;
        Session(Peer peer) { this.peer = peer; }
    }
    private record Quote(String id, SongRef song, BigDecimal amount, String currency, long expires, String contribution) {}
    private record Request(Peer peer, String requestId, SongRef song, Session session, Quote quote) {}
    private record PrefetchRequest(String instance, String entryId, String accountGeneration) {}
    static final class PrefetchRetry {
        private String entry = "";
        private int failures;
        private long retryAt;
        boolean ready(String entryId, long now) {
            if (!entry.equals(entryId)) {
                entry = entryId;
                failures = 0;
            }
            return failures == 0 || failures < 3 && now - retryAt >= 0;
        }
        void failed(long now) {
            retryAt = now + TimeUnit.SECONDS.toNanos(3L << failures++);
        }
    }
    record Purchase(EconomyService.Payment payment, MusicProtocol.Track track, String requestId, String currency) {}
    private record ResolvedAudio(MusicProvider.Audio audio, long at, String accountGeneration) {}
    private record BatchSelection(List<Track> tracks, int skipped) {}
    private record BatchReferenceSelection(List<SongRef> refs, int skipped, int failed) {}
    private record BatchResolved(List<MusicProvider.Audio> resolved, int failed) {}
    private record Receipt(String requestId, boolean ok, String message, long expires) {}
    private record Checkpoint(long queueRevision, long historyRevision, String instance, boolean paused, boolean ready, Purchase purchase) {}
    private static final class ChatSearch {
        final String id = UUID.randomUUID().toString();
        final String query, source;
        int page;
        boolean hasNext, loading;
        long expires;
        ChatSearch(String source, String query) { this.source = source; this.query = query; }
    }

    public MusicServer(Path directory, ServerConfig config, MusicProvider provider, Endpoint endpoint) throws Exception {
        this(directory, config, provider, endpoint, EconomyService.UNAVAILABLE);
    }
    public MusicServer(Path directory, ServerConfig config, MusicProvider provider, Endpoint endpoint, EconomyService economy) throws Exception {
        this(directory, config, provider, endpoint, economy, MusicMessages.load(directory));
    }
    public MusicServer(Path directory, ServerConfig config, MusicProvider provider, Endpoint endpoint, EconomyService economy, MusicMessages messages) throws Exception {
        this(directory, config, provider, endpoint, economy, messages, true);
    }
    /** paidRequests=false ignores paid-song and economy-bridge options, also after /minekumusic reload. */
    public MusicServer(Path directory, ServerConfig config, MusicProvider provider, Endpoint endpoint, EconomyService economy, MusicMessages messages,
                       boolean paidRequests) throws Exception {
        this(directory, config, provider, endpoint, economy, messages, new AccountMembership()::check,
                source -> loginFor(directory, source), System::currentTimeMillis, paidRequests);
    }
    MusicServer(Path directory, ServerConfig config, MusicProvider provider, Endpoint endpoint, EconomyService economy, MusicMessages messages,
                Function<NativeAccount, AccountMembership.Result> verifier, Function<String, ProviderQrLogin> loginFactory, LongSupplier accountClock) throws Exception {
        this(directory, config, provider, endpoint, economy, messages, verifier, loginFactory, accountClock, true);
    }
    MusicServer(Path directory, ServerConfig config, MusicProvider provider, Endpoint endpoint, EconomyService economy, MusicMessages messages,
                Function<NativeAccount, AccountMembership.Result> verifier, Function<String, ProviderQrLogin> loginFactory, LongSupplier accountClock,
                boolean paidRequests) throws Exception {
        this.paidRequests = paidRequests;
        config = paidRequests ? config : config.withoutPaidRequests();
        this.messages = messages;
        this.endpoint = endpoint; this.config = config; this.provider = provider; this.economy = economy; this.directory = directory;
        store = new QueueStore(directory, endpoint);
        engine = new QueueEngine(System::nanoTime, config.playerLimit(), config.queueLimit(), config.cooldownSeconds());
        purchase = store.load(engine);
        accounts = new ServerAccounts(directory, io, disk, this::submit, this::accountsChanged, verifier, accountClock);
        logins = new ServerLogins(directory, this::submit, (player, body) -> {
            Session session = sessions.get(player);
            if (session != null && session.serverLogin && (session.peer.admin() || session.accountSharing && bool(body, "shared", false)))
                send(player, "serverLogin", "", body);
            accountsChanged();
        }, loginFactory, this::commitAccount);
        owner.scheduleAtFixedRate(() -> guarded(() -> {
            boolean ended = engine.ended();
            if (ended) { engine.skip(); audio = null; }
            pump(); prefetchNext(); engine.pruneCooldowns(); logins.expire(); accounts.tick();
            if (ended) persist(false);
            chatSearches.values().removeIf(search -> System.nanoTime() >= search.expires);
            if (purchase != null && !paying && System.nanoTime() >= paymentRetryAt) pay();
            if (++ticks % 60 == 0) receipts.values().removeIf(r -> System.nanoTime() >= r.expires);
            if (lastBroadcastRevision != engine.revision()) queueBroadcast();
            else if (ticks % this.config.syncSeconds() == 0 && !broadcastQueued) broadcast(true);
            if (ticks % 5 == 0) persist(true);
        }), 0, 1, TimeUnit.SECONDS);
    }
    public void receive(Peer peer, byte[] bytes) {
        if (closed.get() || !peer.use() || !ingress.acceptFrame(peer.id(), bytes.length)) return;
        try {
            JsonObject message = decoders.computeIfAbsent(peer.id(), id -> new MusicProtocol.Assembler()).accept(bytes);
            if (message != null && ingress.reserveMessage()) {
                try {
                    owner.execute(() -> {
                        try { guarded(() -> handle(peer, message)); }
                        finally { ingress.releaseMessage(); }
                    });
                } catch (RejectedExecutionException ignored) { ingress.releaseMessage(); }
            }
        } catch (Exception e) {
            decoders.remove(peer.id());
            if (ingress.shouldNotifyInvalid(peer.id())) tell(peer.id(), "protocol.invalid");
        }
    }
    public void disconnect(UUID id) {
        decoders.remove(id);
        ingress.remove(id);
        submit(() -> {
            sessions.remove(id); chatSearches.remove(id);
            logins.cancel(id, "", "");
            requests.removeIf(r -> r.peer.id().equals(id));
            if (!engine.subscribed(id.toString())) return;
            if (engine.unsubscribe(id.toString())) skipByVote();
            changed();
        });
    }
    private void handle(Peer peer, JsonObject message) {
        String type = string(message, "type", ""), rid = string(message, "requestId", "");
        JsonObject body = message.has("body") && message.get("body").isJsonObject() ? message.getAsJsonObject("body") : new JsonObject();
        if (rid.length() > 80) return;
        Session session = sessions.computeIfAbsent(peer.id(), id -> new Session(peer));
        long second = System.nanoTime() / 1_000_000_000L;
        if (session.window != second) { session.window = second; session.messages = 0; }
        if (++session.messages > 20) return;
        if (type.equals("hello")) {
            session.greeted = true;
            session.peer = peer;
            session.chatJoin = bool(body, "chatJoin", false);
            session.openMenu = bool(body, "openMenu", false);
            session.multiSource = bool(body, "multiSource", false);
            session.serverLogin = bool(body, "serverLogin", false);
            session.accountSharing = bool(body, "accountSharing", false);
            session.compactSnapshots = bool(body, "compactSnapshots", false);
            session.paymentStatus = bool(body, "paymentStatus", false);
            session.accountsSent = -1;
            welcome(peer, rid); snapshot(peer.id(), rid, 0); logins.resend(peer.id()); return;
        }
        if (!session.greeted) return;
        if (session.peer.admin() != peer.admin()) session.accountsSent = -1;
        session.peer = peer;
        if (session.results.containsKey(rid)) { send(peer.id(), "result", rid, session.results.get(rid)); return; }
        if (session.pending.contains(rid)) return;
        try {
            switch (type) {
                case "subscribe" -> {
                    boolean wasJoined = engine.subscribed(peer.id().toString());
                    engine.subscribe(peer.id().toString()); result(peer, rid, true, "Joined server music");
                    if (!wasJoined) changed();
                    sendAudio(peer.id());
                    if (!wasJoined && engine.votes() > 0) votePrompt(peer.id());
                }
                case "unsubscribe" -> {
                    session.quote = null;
                    boolean wasJoined = engine.subscribed(peer.id().toString());
                    if (engine.unsubscribe(peer.id().toString())) skipByVote();
                    result(peer, rid, true, "Left server music");
                    if (wasJoined) changed();
                }
                case "ping" -> snapshot(peer.id(), rid, number(body, "sentNanos", 0));
                case "queue" -> queuePage(peer.id(), rid, (int) number(body, "page", 0));
                case "history" -> historyPage(peer.id(), rid, (int) number(body, "page", 0));
                case "search" -> search(peer, rid, string(body, "source", "netease"), string(body, "query", ""), (int) number(body, "page", 0));
                case "catalog" -> catalog(peer, rid, string(body, "source", "netease"), string(body, "kind", ""), (int) number(body, "page", 0));
                case "playlist" -> playlist(peer, rid, string(body, "source", "netease"), string(body, "kind", ""), string(body, "id", ""), (int) number(body, "page", 0));
                case "batchRequest" -> batchRequest(peer, rid, string(body, "source", "netease"), string(body, "kind", ""), string(body, "id", ""));
                case "batchSongs" -> batchSongs(peer, rid, body);
                case "request" -> request(peer, rid, songRef(body));
                case "quoteRequest" -> quote(peer, rid, songRef(body));
                case "confirmRequest" -> confirmRequest(peer, rid, string(body, "quoteId", ""));
                case "cancelRequest" -> {
                    if (session.quote != null && session.quote.id.equals(string(body, "quoteId", ""))) session.quote = null;
                    result(peer, rid, true, "Song request cancelled");
                }
                case "withdraw" -> { engine.remove(peer.id().toString(), string(body, "entryId", ""), false); result(peer, rid, true, "Song withdrawn"); changed(); }
                case "vote" -> vote(peer, rid, string(body, "instance", ""));
                case "refreshAudio" -> refreshAudio(peer, rid, string(body, "instance", ""));
                case "cancelLogin" -> {
                    logins.cancel(peer.id(), string(body, "source", ""), string(body, "sessionId", ""));
                    result(peer, rid, true, "");
                }
                case "contributeAccount" -> {
                    if (!session.accountSharing || !session.serverLogin) throw new QueueEngine.RuleException("Update MineKU Music to share music accounts.");
                    String source = string(body, "source", "");
                    if ("kugou".equals(source)) {
                        String generation = KugouAccount.generation(directory);
                        if (!provider.sources().contains(source) || !generation.equals(string(body, "generation", "")) || !KugouAccount.canShare(directory))
                            throw new QueueEngine.RuleException("The server music account has changed. Please refresh.");
                        logins.start(new ServerLogins.Request(peer.id(), peer.name(), source, true, generation));
                    } else {
                        if (!accounts.generation(source).equals(string(body, "generation", "")) || !accounts.canContribute(source))
                            throw new QueueEngine.RuleException("The server music account has changed. Please refresh.");
                        logins.start(new ServerLogins.Request(peer.id(), peer.name(), source, true, accounts.generation(source)));
                    }
                    result(peer, rid, true, "");
                }
                case "withdrawAccount" -> withdrawAccount(peer, rid, session, string(body, "source", ""), string(body, "generation", ""));
                default -> result(peer, rid, false, "Unknown music operation");
            }
        } catch (Exception e) { result(peer, rid, false, reason(e)); }
    }
    private void withdrawAccount(Peer peer, String rid, Session session, String source, String generation) {
        if (!session.accountSharing) throw new QueueEngine.RuleException("Update MineKU Music to share music accounts.");
        if (!"kugou".equals(source)) {
            CompletionStage<Void> removal = accounts.remove(peer.id(), peer.admin(), source, generation);
            logins.cancelSource(source); session.pending.add(rid);
            removal.whenComplete((ignored, failure) -> submit(() -> result(peer, rid, failure == null,
                    failure == null ? "Music account sharing stopped." : reason(failure))));
            return;
        }
        if (!KugouAccount.generation(directory).equals(generation))
            throw new QueueEngine.RuleException("The server music account has changed. Please refresh.");
        KugouAccount.Owner owner = KugouAccount.owner(directory);
        if (!peer.admin() && (owner == null || !owner.playerId().equals(peer.id().toString())))
            throw new QueueEngine.RuleException("You can only withdraw your own shared music account.");
        logins.cancelSource(source); session.pending.add(rid);
        CompletableFuture.runAsync(() -> {
            try { KugouAccount.remove(directory); }
            catch (Exception e) { throw new CompletionException(e); }
        }, disk).whenComplete((ignored, failure) -> submit(() -> {
            accountsChanged();
            result(peer, rid, failure == null, failure == null ? "Music account sharing stopped." : reason(failure));
        }));
    }
    private void welcome(Peer peer, String rid) {
        JsonObject welcome = new JsonObject();
        welcome.addProperty("version", VERSION); welcome.addProperty("serverId", config.serverId());
        welcome.addProperty("epoch", epoch);
        welcome.addProperty("channelName", config.channelName()); welcome.addProperty("playerId", peer.id().toString());
        welcome.addProperty("canRequest", peer.request()); welcome.addProperty("canVote", peer.vote()); welcome.addProperty("admin", peer.admin());
        welcome.addProperty("requestConfirmation", true);
        welcome.add("sources", GSON.toJsonTree(provider.sources()));
        welcome.addProperty("serverLogin", true);
        welcome.addProperty("accountSharing", true);
        welcome.addProperty("compactSnapshots", true);
        welcome.addProperty("history", true);
        welcome.addProperty("catalog", catalogSupported());
        welcome.addProperty("batchRequest", canBatchRequest(peer));
        welcome.addProperty("batchLimit", config.batchRequestLimit());
        if (!rid.isEmpty() && sessions.get(peer.id()).paymentStatus) {
            welcome.addProperty("paymentStatus", true);
            Receipt recent = receipts.get(peer.id());
            if (purchase != null && purchase.payment.playerId().equals(peer.id())) {
                welcome.add("payment", paymentStatus(purchase.requestId, false, true, paymentNotice.isEmpty()
                        ? EconomyService.Result.pending().message() : paymentNotice));
            } else if (recent != null && System.nanoTime() < recent.expires) {
                welcome.add("payment", paymentStatus(recent.requestId, recent.ok, false, recent.message));
            }
        }
        welcome.addProperty("requestPrice", config.requestPrice().toPlainString()); welcome.addProperty("currencyName", config.currencyName());
        send(peer.id(), "welcome", rid, welcome);
    }
    private JsonObject paymentStatus(String rid, boolean ok, boolean pending, String text) {
        JsonObject body = new JsonObject();
        body.addProperty("requestId", rid); body.addProperty("ok", ok);
        body.addProperty("pending", pending); body.addProperty("message", text);
        return body;
    }
    private void rememberReceipt(Purchase accepted, boolean ok, String message) {
        UUID id = accepted.payment.playerId();
        receipts.remove(id);
        receipts.put(id, new Receipt(accepted.requestId, ok, message, System.nanoTime() + TimeUnit.MINUTES.toNanos(30)));
        if (receipts.size() > 1024) receipts.pollFirstEntry();
    }
    private void vote(Peer peer, String rid, String expectedInstance) {
        if (!peer.vote()) throw new QueueEngine.RuleException("You do not have permission to vote");
        if (!expectedInstance.isEmpty() && !engine.instance().equals(expectedInstance))
            throw new QueueEngine.RuleException("This skip vote has expired because the song changed");
        int previousVotes = engine.votes();
        boolean skip = engine.vote(peer.id().toString(), peer.name());
        if (engine.votes() == previousVotes) {
            result(peer, rid, true, "You have already voted for this song");
            return;
        }
        if (skip) skipByVote();
        else sessions.keySet().stream().filter(id -> engine.subscribed(id.toString())).forEach(this::votePrompt);
        result(peer, rid, true, "Vote recorded"); changed();
    }
    private void votePrompt(UUID id) {
        if (engine.current() == null) return;
        endpoint.votePrompt(id, voteNotice("vote.prompt"), "/minekumusic vote " + engine.instance());
    }
    private Component voteNotice(String key) {
        return messages.render(key, "song", engine.current().track.name, "votes", engine.votes(),
                "required", engine.votesRequired(), "listeners", engine.listeners())
                .append(Component.space()).append(messages.render("vote.participants",
                        "initiator", engine.voteInitiator(), "voters", String.join("、", engine.voterNames())));
    }
    private void tell(UUID id, String key, Object... args) { endpoint.notice(id, messages.render(key, args)); }
    private void announceRequest(Entry entry) {
        try { endpoint.announce(MusicChat.requestAnnouncement(messages, config.channelName(), entry.requesterName, entry.track)); }
        catch (Exception e) { endpoint.log("Could not announce the song request", e); }
    }
    private void joinFromChat(Peer peer) {
        Session session = sessions.get(peer.id());
        if (session == null) { tell(peer.id(), "join.client-missing"); return; }
        if (engine.subscribed(peer.id().toString())) { tell(peer.id(), "join.already"); return; }
        if (!session.chatJoin) { tell(peer.id(), "join.client-update"); return; }
        JsonObject body = new JsonObject(); body.addProperty("epoch", epoch);
        send(peer.id(), "joinChannel", "", body);
        tell(peer.id(), "join.connecting", "channel", config.channelName());
    }
    private void tellListeners(Component content) {
        sessions.keySet().stream().filter(id -> engine.subscribed(id.toString())).forEach(id -> endpoint.notice(id, content));
    }
    private void skipByVote() {
        if (engine.current() == null) return;
        tellListeners(voteNotice("vote.passed"));
        engine.skip(); audio = null;
    }
    private void request(Peer peer, String rid, SongRef id) {
        if (config.requestPrice().signum() > 0) throw new QueueEngine.RuleException("Update MineKU Music and confirm the request price before requesting songs");
        enqueue(peer, rid, id, new Quote("", id, BigDecimal.ZERO, config.currencyName(), 0, ""));
    }
    private void validateRequest(Peer peer, SongRef id) {
        if (!peer.request()) throw new QueueEngine.RuleException("You do not have permission to request songs");
        if (!provider.sources().contains(id.source)) throw new QueueEngine.RuleException("Unsupported music source or song ID");
        if (!id.source.equals("netease") && (sessions.get(peer.id()) == null || !sessions.get(peer.id()).multiSource))
            throw new QueueEngine.RuleException("Update MineKU Music to request this source");
        engine.validateRequest(peer.id().toString(), id);
        if (purchase != null) throw new QueueEngine.RuleException("A payment is still being checked; please wait");
        if (requests.size() >= 100 || requests.stream().anyMatch(r -> r.peer.id().equals(peer.id())))
            throw new QueueEngine.RuleException("A song request is already being processed");
        if (!sessions.containsKey(peer.id())) throw new QueueEngine.RuleException("Join the channel using MineKU Music before requesting songs");
    }
    private void quote(Peer peer, String rid, SongRef id) {
        quote(peer, rid, id, false);
    }
    private void quote(Peer peer, String rid, SongRef id, boolean updated) {
        validateRequest(peer, id);
        String contribution = config.requestPrice().signum() > 0 ? discount(peer, id.source) : "";
        if (store.recovering() && config.requestPrice().signum() > 0 && contribution.isEmpty())
            throw new QueueEngine.RuleException("Paid requests are paused during queue recovery");
        Quote quote = new Quote(UUID.randomUUID().toString(), id, contribution.isEmpty() ? config.requestPrice() : BigDecimal.ZERO,
                config.currencyName(), System.nanoTime() + TimeUnit.SECONDS.toNanos(60), contribution);
        sessions.get(peer.id()).quote = quote;
        JsonObject body = new JsonObject(); body.addProperty("quoteId", quote.id); songFields(body, id);
        body.addProperty("amount", quote.amount.toPlainString()); body.addProperty("currencyName", quote.currency); body.addProperty("expiresInMs", 60000);
        body.addProperty("discountReason", contribution.isEmpty() ? "" : "contribution"); body.addProperty("updated", updated);
        send(peer.id(), "requestQuote", rid, body);
        result(peer, rid, true, updated ? "Your song request price changed. Please confirm the new price." : "Confirm the song request in the music player");
    }
    private boolean priceMatches(Peer peer, Quote quote) {
        String contribution = config.requestPrice().signum() > 0 ? discount(peer, quote.song.source) : "";
        BigDecimal amount = contribution.isEmpty() ? config.requestPrice() : BigDecimal.ZERO;
        return quote.amount.compareTo(amount) == 0 && quote.currency.equals(config.currencyName()) && Objects.equals(quote.contribution, contribution);
    }
    private void confirmRequest(Peer peer, String rid, String quoteId) {
        Session session = sessions.get(peer.id());
        Quote quote = session == null ? null : session.quote;
        if (rid.isBlank() || quote == null || !quote.id.equals(quoteId) || System.nanoTime() >= quote.expires)
            throw new QueueEngine.RuleException("The song request confirmation expired; please select the song again");
        session.quote = null;
        session.pending.add(rid);
        CompletionStage<Void> check = contributor(peer, quote.song.source) && !"kugou".equals(quote.song.source)
                ? accounts.check(quote.song.source) : CompletableFuture.completedFuture(null);
        check.whenComplete((ignored, failure) -> submit(() -> {
            if (sessions.get(peer.id()) != session) return;
            try {
                if (failure != null) throw new IllegalStateException(reason(failure));
                if (!priceMatches(peer, quote)) quote(peer, rid, quote.song, true);
                else enqueue(peer, rid, quote.song, quote);
            } catch (Exception e) { result(peer, rid, false, reason(e)); }
        }));
    }
    private void enqueue(Peer peer, String rid, SongRef id, Quote quote) {
        validateRequest(peer, id);
        if (!quote.song.equals(id) || !priceMatches(peer, quote))
            throw new QueueEngine.RuleException("The song request confirmation expired; please select the song again");
        Session session = sessions.get(peer.id());
        session.pending.add(rid); requests.add(new Request(peer, rid, id, session, quote)); nextRequest();
    }
    private void nextRequest() {
        if (requesting || purchase != null || requests.isEmpty() || closed.get()) return;
        Request request = requests.remove(); requesting = true;
        if (!engine.automatic()) idle.reset(false);
        String generation = audioGeneration(request.song.source);
        CompletableFuture.supplyAsync(() -> new ResolvedAudio(resolve(request.song), System.nanoTime(), generation), io).whenComplete((resolved, failure) -> submit(() -> {
            CompletionStage<Void> check = failure == null && !request.quote.contribution.isEmpty()
                    ? accounts.check(request.song.source) : CompletableFuture.completedFuture(null);
            check.whenComplete((ignored, checkFailure) -> submit(() -> finishRequest(request, resolved, failure != null ? failure : checkFailure)));
        }));
    }
    private void finishRequest(Request request, ResolvedAudio resolved, Throwable failure) {
            requesting = false;
            try {
                if (sessions.get(request.peer.id()) != request.session) return;
                if (failure != null) throw new IllegalStateException(reason(failure));
                if (!priceMatches(request.peer, request.quote)) { quote(request.peer, request.requestId, request.song, true); return; }
                if (!audioGeneration(request.song.source).equals(resolved.accountGeneration))
                    throw new QueueEngine.RuleException("The server music account has changed. Please refresh.");
                engine.validateRequest(request.peer.id().toString(), request.song);
                if (request.quote.amount.signum() == 0) {
                    Entry added = engine.add(request.peer.id().toString(), request.peer.name(), resolved.audio.track());
                    reuseImmediateAudio(added, resolved);
                    announceRequest(added);
                    result(request.peer, request.requestId, true, "Song added to the queue"); changed();
                } else {
                    String backend = economy.route(request.peer.id());
                    EconomyService.Payment payment = new EconomyService.Payment(request.quote.id, request.peer.id(), request.peer.name(), request.quote.amount, backend, System.currentTimeMillis());
                    purchase = new Purchase(payment, resolved.audio.track(), request.requestId, request.quote.currency);
                    paymentState = "processing";
                    purchaseAudio = resolved;
                    pay();
                    if (request.session.paymentStatus) send(request.peer.id(), "result", request.requestId,
                            paymentStatus(request.requestId, false, true, "Processing song payment"));
                }
            } catch (Exception e) { result(request.peer, request.requestId, false, reason(e)); }
            finally { nextRequest(); }
    }
    private void reuseImmediateAudio(Entry added, ResolvedAudio source) {
        if (source == null || engine.current() != null || engine.queue().isEmpty() || engine.queue().getFirst() != added) return;
        prefetchedEntryId = added.entryId;
        prefetchedAudio = source;
    }
    private boolean fresh(ResolvedAudio source, Entry entry) {
        return System.nanoTime() - source.at <= PREFETCH_MAX_AGE_NANOS
                && audioGeneration(entry.track.ref().source).equals(source.accountGeneration);
    }
    private void pay() {
        if (purchase == null || paying) return;
        paying = true;
        Purchase accepted = purchase;
        persist(true).whenComplete((ignored, error) -> submit(() -> {
            if (error != null) {
                paymentState = "blocked";
                paying = false; paymentRetryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                String warning = "Could not save the song request; payment processing is paused. Retrying.";
                if (paymentNotice.equals(warning)) return;
                paymentNotice = warning;
                send(accepted.payment.playerId(), "result", accepted.requestId, paymentStatus(accepted.requestId, false, true, paymentNotice));
                endpoint.notice(accepted.payment.playerId(), messages.translated(paymentNotice, false));
            } else withdraw(accepted);
        }));
    }
    private void withdraw(Purchase accepted) {
        CompletionStage<EconomyService.Result> payment;
        try { payment = economy.charge(accepted.payment); }
        catch (Exception e) { payment = CompletableFuture.completedFuture(EconomyService.Result.pending()); }
        payment.whenComplete((receipt, failure) -> submit(() -> {
            paying = false;
            if (purchase != accepted) return;
            EconomyService.Result outcome = failure == null && receipt != null ? receipt : EconomyService.Result.pending();
            Peer player = new Peer(accepted.payment.playerId(), accepted.payment.playerName(), true, true, true, false);
            if (outcome.status() == EconomyService.Status.PENDING || outcome.status() == EconomyService.Status.UNKNOWN) {
                paymentState = outcome.status() == EconomyService.Status.UNKNOWN ? "unknown" : "pending";
                paymentRetryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                String text = outcome.message() + " [" + accepted.payment.id() + "]";
                if (!text.equals(paymentNotice)) {
                    paymentNotice = text;
                    send(player.id(), "result", accepted.requestId, paymentStatus(accepted.requestId, false, true, text));
                    Component status = messages.render("payment.pending", "reason", messages.translated(outcome.message(), false), "transaction", accepted.payment.id());
                    endpoint.notice(player.id(), status);
                    tell(CONSOLE, "payment.console", "status", status, "player", player.id(), "backend", accepted.payment.backend());
                }
                return;
            }
            ResolvedAudio validated = purchaseAudio;
            purchase = null; purchaseAudio = null; paymentNotice = "";
            if (outcome.status() == EconomyService.Status.PAID) {
                long before = engine.revision();
                Entry added = engine.addAccepted(accepted.payment.id(), player.id().toString(), player.name(), accepted.track);
                reuseImmediateAudio(added, validated);
                if (engine.revision() != before) announceRequest(added);
                String text = "Song added to the queue; paid " + accepted.payment.amount().toPlainString() + " " + accepted.currency;
                Component paid = messages.render("payment.paid", "amount", accepted.payment.amount().toPlainString(), "currency", accepted.currency);
                rememberReceipt(accepted, true, text);
                result(player, accepted.requestId, true, text, paid);
                if (sessions.containsKey(player.id()) && !accepted.requestId.startsWith("cmd:")) endpoint.notice(player.id(), paid);
            } else {
                rememberReceipt(accepted, false, outcome.message());
                result(player, accepted.requestId, false, outcome.message());
            }
            changed(); nextRequest();
        }));
    }
    private MusicProvider.Audio resolve(SongRef id) {
        long start = System.nanoTime();
        boolean success = false;
        try {
            MusicProvider.Audio resolved = provider.resolve(id);
            if (resolved == null || resolved.lrc() == null || resolved.yrc() == null)
                throw new IllegalStateException("Music provider returned an incomplete audio response");
            QueueEngine.validateTrack(resolved.track());
            if (!id.equals(resolved.track().ref())) throw new IllegalStateException("Unsupported music source or song ID");
            validateAudioAddress(resolved.url());
            if (resolved.lrc().length() > 256 * 1024 || resolved.yrc().length() > 256 * 1024)
                throw new IllegalStateException("Music lyrics response is too large");
            success = true;
            return resolved;
        } catch (Exception e) { throw new CompletionException(e); }
        finally { sample(id.source, false, success, start); }
    }
    private static void validateAudioAddress(String address) {
        if (address == null || address.isBlank() || address.length() > 8192
                || address.chars().anyMatch(Character::isISOControl))
            throw new IllegalStateException("Unsupported audio address");
        try {
            URI uri = URI.create(address);
            if (uri.getScheme() == null || !Set.of("http", "https").contains(uri.getScheme().toLowerCase(Locale.ROOT))
                    || uri.getHost() == null || uri.getUserInfo() != null)
                throw new IllegalStateException("Unsupported audio address");
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Unsupported audio address");
        }
    }
    private void sample(String source, boolean search, boolean success, long start) {
        if (!"netease".equals(source) && !"qq".equals(source) && !"kugou".equals(source)) return;
        long now = System.nanoTime();
        SourceSample sample = new SourceSample(search, success, TimeUnit.NANOSECONDS.toMillis(now - start), now);
        submit(() -> samples.put(source, sample));
    }
    private CompletableFuture<MusicProvider.Search> searchAsync(String source, String query, int page, int size) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                long start = System.nanoTime();
                boolean success = false;
                try {
                    MusicProvider.Search found = provider.search(source, query, page, size);
                    if (found == null || found.tracks() == null || found.tracks().size() > PAGE_SIZE)
                        throw new IllegalStateException("Music search returned an invalid result");
                    found.tracks().forEach(QueueEngine::validateTrack);
                    success = true;
                    return found;
                } catch (Exception e) { throw new CompletionException(e); }
                finally { sample(source, true, success, start); }
            }, searches);
        } catch (RejectedExecutionException full) {
            return CompletableFuture.failedFuture(new IllegalStateException("Please wait for the current search"));
        }
    }
    private void search(Peer peer, String rid, String source, String query, int page) {
        if (query.isBlank() || query.length() > 120 || page < 0 || page > 100) throw new IllegalArgumentException("Invalid search");
        Session session = sessions.get(peer.id());
        if (session.pending.size() >= 4) throw new IllegalArgumentException("Please wait for the current search");
        session.pending.add(rid);
        searchAsync(source, query, page, PAGE_SIZE).whenComplete((found, failure) -> submit(() -> {
            if (sessions.get(peer.id()) != session) return;
            if (failure != null) { result(peer, rid, false, reason(failure)); return; }
            JsonObject body = new JsonObject(); body.addProperty("query", query); body.addProperty("page", page); body.addProperty("source", source);
            body.addProperty("hasNext", found.hasNext()); body.add("tracks", GSON.toJsonTree(found.tracks()));
            send(peer.id(), "searchResults", rid, body); result(peer, rid, true, "");
        }));
    }
    private boolean catalogSupported() { return provider.sources().stream().anyMatch(provider::supportsCatalog); }
    private boolean canBatchRequest(Peer peer) {
        return catalogSupported() && config.batchRequestEnabled() && (!config.batchRequestAdminOnly() || peer.admin())
                && peer.request() && config.requestPrice().signum() == 0;
    }
    private static boolean playlistKind(String kind) { return "charts".equals(kind) || "playlists".equals(kind); }
    private void validateCatalog(String source, String kind, int page) {
        if (source == null || source.isEmpty() || !provider.sources().contains(source) || !provider.supportsCatalog(source))
            throw new QueueEngine.RuleException("Unsupported music source or song ID");
        if (!playlistKind(kind)) throw new QueueEngine.RuleException("Invalid playlist");
        if (page < 0 || page > 100) throw new QueueEngine.RuleException("Invalid playlist page");
    }
    private static void validatePlaylistId(String id) {
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) throw new QueueEngine.RuleException("Invalid playlist");
    }
    private static void validatePlaylistItem(MusicProvider.Playlist item) {
        if (item == null || item.id() == null || !item.id().matches("[1-9][0-9]{0,18}")
                || item.name() == null || item.name().isBlank() || item.name().length() > 256
                || item.name().chars().anyMatch(Character::isISOControl)
                || item.coverUrl() == null || item.coverUrl().length() > 2048
                || item.trackCount() < 0 || item.group() == null || item.group().length() > 128)
            throw new IllegalStateException("Music catalog failed");
    }
    private void catalog(Peer peer, String rid, String source, String kind, int page) {
        validateCatalog(source, kind, page);
        Session session = sessions.get(peer.id());
        if (session == null) return;
        if (session.pending.size() >= 4) throw new IllegalArgumentException("Please wait for the current search");
        session.pending.add(rid);
        catalogAsync(source, kind, page).whenComplete((found, failure) -> submit(() -> {
            if (sessions.get(peer.id()) != session) return;
            if (failure != null) { result(peer, rid, false, reason(failure)); return; }
            JsonObject body = new JsonObject();
            body.addProperty("source", source); body.addProperty("kind", kind); body.addProperty("page", page);
            body.addProperty("hasNext", found.hasNext()); body.add("items", GSON.toJsonTree(found.items()));
            send(peer.id(), "catalogResults", rid, body);
            result(peer, rid, true, "");
        }));
    }
    private CompletableFuture<MusicProvider.Catalog> catalogAsync(String source, String kind, int page) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                long start = System.nanoTime();
                boolean success = false;
                try {
                    MusicProvider.Catalog found = provider.catalog(source, kind, page);
                    if (found == null || found.items() == null || found.items().size() > 200)
                        throw new IllegalStateException("Music catalog failed");
                    found.items().forEach(MusicServer::validatePlaylistItem);
                    success = true;
                    return found;
                } catch (Exception e) { throw new CompletionException(e); }
                finally { sample(source, true, success, start); }
            }, searches);
        } catch (RejectedExecutionException full) {
            return CompletableFuture.failedFuture(new IllegalStateException("Please wait for the current search"));
        }
    }
    private void playlist(Peer peer, String rid, String source, String kind, String id, int page) {
        validateCatalog(source, kind, page);
        validatePlaylistId(id);
        Session session = sessions.get(peer.id());
        if (session == null) return;
        if (session.pending.size() >= 4) throw new IllegalArgumentException("Please wait for the current search");
        session.pending.add(rid);
        playlistAsync(source, kind, id, page).whenComplete((found, failure) -> submit(() -> {
            if (sessions.get(peer.id()) != session) return;
            if (failure != null) { result(peer, rid, false, reason(failure)); return; }
            JsonObject body = new JsonObject();
            body.addProperty("source", source); body.addProperty("kind", kind); body.addProperty("id", id);
            body.addProperty("name", found.name()); body.addProperty("coverUrl", found.coverUrl());
            body.addProperty("trackCount", found.trackCount()); body.addProperty("page", page);
            body.addProperty("hasNext", found.hasNext()); body.add("tracks", GSON.toJsonTree(found.tracks()));
            send(peer.id(), "playlistTracks", rid, body);
            result(peer, rid, true, "");
        }));
    }
    private CompletableFuture<MusicProvider.PlaylistPage> playlistAsync(String source, String kind, String id, int page) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                long start = System.nanoTime();
                boolean success = false;
                try {
                    MusicProvider.PlaylistPage found = provider.playlist(source, kind, id, page, PAGE_SIZE);
                    if (found == null || found.name() == null || found.name().isBlank() || found.name().length() > 256
                            || found.name().chars().anyMatch(Character::isISOControl)
                            || found.coverUrl() == null || found.coverUrl().length() > 2048
                            || found.trackCount() < 0 || found.tracks() == null || found.tracks().size() > PAGE_SIZE)
                        throw new IllegalStateException("Music catalog failed");
                    for (Track track : found.tracks()) {
                        if (!source.equals(track.ref().source)) throw new IllegalStateException("Music catalog failed");
                        QueueEngine.validateTrack(track);
                    }
                    success = true;
                    return found;
                } catch (Exception e) { throw new CompletionException(e); }
                finally { sample(source, true, success, start); }
            }, searches);
        } catch (RejectedExecutionException full) {
            return CompletableFuture.failedFuture(new IllegalStateException("Please wait for the current search"));
        }
    }
    private static ProviderQrLogin loginFor(Path directory, String source) {
        if ("kugou".equals(source)) return new KugouQrLogin(directory);
        return "qq".equals(source) ? new QqQrLogin() : new NeteaseQrLogin();
    }
    private CompletionStage<Void> commitAccount(ServerLogins.Request request, NativeAccount account, BooleanSupplier begin) {
        if (!"kugou".equals(request.source())) return accounts.accept(request, account, begin);
        try {
            if (!begin.getAsBoolean()) throw new CancellationException();
            String generation = KugouAccount.generation(directory);
            if (!generation.equals(request.generation()) || request.shared() && !KugouAccount.canShare(directory))
                return CompletableFuture.failedFuture(new ServerAccounts.Failure("changed", "The server music account has changed. Please refresh."));
            if (closed.get()) throw new CancellationException();
            KugouAccount.save(directory, account);
            if (request.shared()) KugouAccount.saveOwner(directory, request.player().toString(), request.name());
            else KugouAccount.clearOwner(directory);
            return CompletableFuture.completedFuture(null);
        } catch (Exception e) { return CompletableFuture.failedFuture(e); }
    }
    private String audioGeneration(String source) {
        return Set.of("netease", "qq").contains(source) ? accounts.audioGeneration(source) : provider.accountGeneration(source);
    }
    private String discount(Peer peer, String source) {
        if ("kugou".equals(source)) {
            KugouAccount.Owner owner = KugouAccount.owner(directory);
            return owner != null && owner.playerId().equals(peer.id().toString()) && "valid".equals(KugouAccount.state(directory))
                    ? owner.generation() : "";
        }
        return Set.of("netease", "qq").contains(source) ? accounts.discount(peer.id(), source) : "";
    }
    private boolean contributor(Peer peer, String source) {
        if ("kugou".equals(source)) {
            KugouAccount.Owner owner = KugouAccount.owner(directory);
            return owner != null && owner.playerId().equals(peer.id().toString());
        }
        return Set.of("netease", "qq").contains(source) && accounts.contributor(peer.id(), source);
    }
    private void batchRequest(Peer peer, String rid, String source, String kind, String id) {
        validateCatalog(source, kind, 0);
        validatePlaylistId(id);
        Session session = sessions.get(peer.id());
        if (session == null) throw new QueueEngine.RuleException("Join the channel using MineKU Music before requesting songs");
        if (!source.equals("netease") && !session.multiSource)
            throw new QueueEngine.RuleException("Update MineKU Music to request this source");
        int room = prepareBatch(peer, session);
        session.pending.add(rid);
        activeBatches.add(peer.id());
        int fetchLimit = room >= MusicProvider.MAX_PLAYLIST_BATCH / 2 ? MusicProvider.MAX_PLAYLIST_BATCH
                : Math.min(MusicProvider.MAX_PLAYLIST_BATCH, Math.max(room * 2, 20));
        CompletableFuture.supplyAsync(() -> {
            try { return fetchPlaylistTracks(source, kind, id, fetchLimit); }
            catch (Exception e) { throw new CompletionException(e); }
        }, batches).whenComplete((tracks, failure) -> submit(() -> {
            if (sessions.get(peer.id()) != session) { activeBatches.remove(peer.id()); return; }
            if (failure != null) { activeBatches.remove(peer.id()); result(peer, rid, false, reason(failure)); return; }
            try {
                engine.validateBatchRequest(peer.id().toString());
                int available = batchRoom();
                if (available <= 0) throw new QueueEngine.RuleException("The queue is full");
                BatchSelection selection = selectBatchTracks(tracks, available);
                if (selection.tracks().isEmpty())
                    throw new QueueEngine.RuleException("No songs from this playlist can be added");
                Set<String> sources = Set.of(source);
                String generation = batchGeneration(sources);
                List<SongRef> refs = selection.tracks().stream().map(Track::ref).toList();
                CompletableFuture.supplyAsync(() -> resolveBatch(refs), batches)
                        .whenComplete((resolved, error) -> submit(() ->
                                finishBatch(peer, rid, session, selection.skipped(), sources, generation, resolved, error, 0)));
            } catch (Exception e) {
                activeBatches.remove(peer.id());
                result(peer, rid, false, reason(e));
            }
        }));
    }
    /** Batch requests sent by the client from its own playlists, charts or recommendations. */
    private void batchSongs(Peer peer, String rid, JsonObject body) {
        JsonElement raw = body.get("tracks");
        if (raw == null || !raw.isJsonArray() || raw.getAsJsonArray().isEmpty() || raw.getAsJsonArray().size() > MAX_CLIENT_BATCH)
            throw new QueueEngine.RuleException("Invalid playlist");
        List<SongRef> refs = new ArrayList<>();
        for (JsonElement element : raw.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            String source = string(row, "source", ""), nativeId = string(row, "nativeId", "");
            if (source.isEmpty() || nativeId.isEmpty() || nativeId.length() > 128
                    || nativeId.chars().anyMatch(Character::isISOControl)) continue;
            refs.add(new SongRef(source, nativeId));
        }
        if (refs.isEmpty()) throw new QueueEngine.RuleException("Invalid playlist");
        Session session = sessions.get(peer.id());
        if (session == null) throw new QueueEngine.RuleException("Join the channel using MineKU Music before requesting songs");
        if (!session.multiSource && refs.stream().anyMatch(ref -> !"netease".equals(ref.source)))
            throw new QueueEngine.RuleException("Update MineKU Music to request this source");
        prepareBatch(peer, session);
        session.pending.add(rid);
        activeBatches.add(peer.id());
        submit(() -> {
            if (sessions.get(peer.id()) != session) { activeBatches.remove(peer.id()); return; }
            try {
                engine.validateBatchRequest(peer.id().toString());
                int available = batchRoom();
                if (available <= 0) throw new QueueEngine.RuleException("The queue is full");
                BatchReferenceSelection selection = selectBatchRefs(refs, available);
                if (selection.refs().isEmpty())
                    throw new QueueEngine.RuleException("No songs from this playlist can be added");
                Set<String> sources = selection.refs().stream().map(ref -> ref.source)
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                String generation = batchGeneration(sources);
                CompletableFuture.supplyAsync(() -> resolveBatch(selection.refs()), batches)
                        .whenComplete((resolved, error) -> submit(() ->
                                finishBatch(peer, rid, session, selection.skipped(), sources, generation, resolved, error, selection.failed())));
            } catch (Exception e) {
                activeBatches.remove(peer.id());
                result(peer, rid, false, reason(e));
            }
        });
    }
    /** Available queue slots for a batch, respecting an unlimited batch or queue limit (-1). */
    private int batchRoom() {
        int room = engine.queueRoom();
        int limit = config.batchRequestLimit();
        return limit < 0 ? room : Math.min(limit, room);
    }
    /** Shared batch request checks; returns the available queue slots for this request. */
    private int prepareBatch(Peer peer, Session session) {
        if (!config.batchRequestEnabled()) throw new QueueEngine.RuleException("Playlist batch requests are disabled");
        if (config.batchRequestAdminOnly() && !peer.admin())
            throw new QueueEngine.RuleException("Only administrators can add a whole playlist to the queue");
        if (!peer.request()) throw new QueueEngine.RuleException("You do not have permission to request songs");
        if (config.requestPrice().signum() > 0)
            throw new QueueEngine.RuleException("Playlist batch requests are unavailable when paid requests are enabled");
        if (activeBatches.contains(peer.id()) || session.pending.size() >= 4 || purchase != null
                || requests.stream().anyMatch(r -> r.peer.id().equals(peer.id())))
            throw new QueueEngine.RuleException("A song request is already being processed");
        engine.validateBatchRequest(peer.id().toString());
        int room = batchRoom();
        if (room <= 0) throw new QueueEngine.RuleException("The queue is full");
        return room;
    }
    private List<Track> fetchPlaylistTracks(String source, String kind, String id, int limit) throws Exception {
        List<Track> tracks = provider.playlistTracks(source, kind, id, limit);
        if (tracks == null || tracks.size() > MusicProvider.MAX_PLAYLIST_BATCH) throw new IllegalStateException("Music catalog failed");
        List<Track> valid = new ArrayList<>();
        for (Track track : tracks) {
            if (valid.size() >= limit) break;
            try {
                if (track == null || !source.equals(track.ref().source)) continue;
                QueueEngine.validateTrack(track);
                valid.add(track);
            } catch (RuntimeException ignored) { /* Skip malformed provider entries. */ }
        }
        return valid;
    }
    private BatchSelection selectBatchTracks(List<Track> tracks, int limit) {
        Set<SongRef> present = new HashSet<>();
        if (engine.current() != null) present.add(engine.current().track.ref());
        for (Entry entry : engine.queue()) present.add(entry.track.ref());
        List<Track> selected = new ArrayList<>();
        int skipped = 0;
        for (Track track : tracks) {
            if (selected.size() >= limit) break;
            try {
                if (!present.add(track.ref())) { skipped++; continue; }
                QueueEngine.validateTrack(track);
                selected.add(track);
            } catch (RuntimeException ignored) { /* Skip invalid entries. */ }
        }
        return new BatchSelection(selected, skipped);
    }
    private BatchReferenceSelection selectBatchRefs(List<SongRef> refs, int limit) {
        Set<SongRef> present = new HashSet<>();
        if (engine.current() != null) present.add(engine.current().track.ref());
        for (Entry entry : engine.queue()) present.add(entry.track.ref());
        Set<String> supported = new HashSet<>(provider.sources());
        List<SongRef> selected = new ArrayList<>();
        int skipped = 0, failed = 0;
        for (SongRef ref : refs) {
            if (selected.size() >= limit) break;
            if (!supported.contains(ref.source)) { failed++; continue; }
            if (!present.add(ref)) { skipped++; continue; }
            selected.add(ref);
        }
        return new BatchReferenceSelection(List.copyOf(selected), skipped, failed);
    }
    private String batchGeneration(Set<String> sources) {
        StringBuilder value = new StringBuilder();
        for (String source : sources) value.append(source).append('=').append(audioGeneration(source)).append(';');
        return value.toString();
    }
    private BatchResolved resolveBatch(List<SongRef> candidates) {
        try {
            MusicProvider.Resolution result = provider.resolveBatch(candidates);
            if (result == null || result.resolved() == null) throw new IllegalStateException("Music provider returned no batch result");
            int missing = Math.max(0, candidates.size() - result.resolved().size() - result.failed());
            return new BatchResolved(List.copyOf(result.resolved()), result.failed() + missing);
        } catch (Exception e) {
            return new BatchResolved(List.of(), candidates.size());
        }
    }
    private void finishBatch(Peer peer, String rid, Session session, int skipped, Set<String> sources, String generation,
                             BatchResolved resolved, Throwable error, int failedSeed) {
        activeBatches.remove(peer.id());
        if (sessions.get(peer.id()) != session) return;
        try {
            if (error != null) throw error instanceof Exception exception ? exception : new CompletionException(error);
            engine.validateBatchRequest(peer.id().toString());
            if (!generation.equals(batchGeneration(sources)))
                throw new QueueEngine.RuleException("The server music account has changed. Please refresh.");
            int room = batchRoom();
            if (room <= 0) throw new QueueEngine.RuleException("The queue is full");
            List<MusicProvider.Audio> fresh = resolved == null ? List.of() : resolved.resolved();
            List<Track> tracks = new ArrayList<>();
            for (MusicProvider.Audio audio : fresh) tracks.add(audio.track());
            List<Entry> added = engine.addBatch(peer.id().toString(), peer.name(), tracks, room);
            if (added.isEmpty()) throw new QueueEngine.RuleException("No songs from this playlist can be added");
            if (engine.current() == null) {
                Entry first = added.getFirst();
                for (MusicProvider.Audio audio : fresh) if (audio.track().ref().equals(first.track.ref())) {
                    reuseImmediateAudio(first, new ResolvedAudio(audio, System.nanoTime(), audioGeneration(first.track.ref().source)));
                    break;
                }
            }
            int failed = (resolved == null ? 0 : resolved.failed()) + failedSeed;
            int duplicates = Math.max(0, tracks.size() - added.size());
            announceBatch(peer.name(), added.size());
            JsonObject extra = new JsonObject();
            extra.addProperty("added", added.size());
            extra.addProperty("skipped", skipped + duplicates);
            extra.addProperty("failed", failed);
            result(peer, rid, true, "Playlist songs added to the queue",
                    messages.translated("Playlist songs added to the queue", true), extra);
            changed();
        } catch (Exception e) { result(peer, rid, false, reason(e)); }
    }
    private void announceBatch(String requesterName, int count) {
        try { endpoint.announce(MusicChat.batchAnnouncement(messages, config.channelName(), requesterName, count)); }
        catch (Exception e) { endpoint.log("Could not announce the song requests", e); }
    }
    private void startChatSearch(Peer peer, String source, String query) {
        if (query.isBlank() || query.length() > 120) throw messages.failure("search.invalid");
        ChatSearch previous = chatSearches.get(peer.id());
        if (previous != null && previous.loading) throw messages.failure("search.busy");
        ChatSearch search = new ChatSearch(source, query);
        chatSearches.put(peer.id(), search);
        loadChatSearch(peer, search, 0);
    }
    private void chatSearchPage(Peer peer, int page, String expectedId) {
        ChatSearch search = chatSearches.get(peer.id());
        if (search == null || System.nanoTime() >= search.expires || !expectedId.isEmpty() && !search.id.equals(expectedId))
            throw messages.failure("search.expired");
        if (search.loading) throw messages.failure("search.busy");
        if (page < 0 || page > 100 || page > search.page + 1 || page == search.page + 1 && !search.hasNext)
            throw messages.failure("search.invalid-page");
        loadChatSearch(peer, search, page);
    }
    private void loadChatSearch(Peer peer, ChatSearch search, int page) {
        search.loading = true;
        search.expires = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
        tell(peer.id(), "search.loading", "query", search.query, "page", page + 1);
        searchAsync(search.source, search.query, page, MusicChat.SEARCH_PAGE_SIZE).whenComplete((found, error) -> submit(() -> {
            if (chatSearches.get(peer.id()) != search) return;
            search.loading = false;
            if (error != null) {
                endpoint.chat(peer.id(), List.of(messages.render("search.failed", "reason", messages.translated(reason(error), false))));
                return;
            }
            if (page > 0 && found.tracks().isEmpty()) {
                if (page == search.page + 1) search.hasNext = false;
                endpoint.chat(peer.id(), List.of(messages.render("search.no-more")));
                return;
            }
            search.page = page; search.hasNext = found.hasNext() && page < 100;
            endpoint.chat(peer.id(), MusicChat.search(messages, peer, search.query, search.id, page, found.tracks(), search.hasNext));
        }));
    }
    private boolean canAutoplay() {
        return !config.idlePlaylist().isEmpty() && engine.listeners() > 0 && !engine.paused()
                && engine.current() == null && engine.queue().isEmpty() && !requesting && requests.isEmpty() && purchase == null;
    }
    private void autoplay() {
        if (!canAutoplay()) { idle.reset(false); return; }
        IdlePlaylist.Attempt attempt = idle.poll(config, System.nanoTime());
        if (attempt == null) return;
        String source = attempt.song().source;
        String generation = audioGeneration(source);
        CompletableFuture.supplyAsync(() -> resolve(attempt.song()), io).whenComplete((resolved, failure) -> submit(() -> {
            if (!canAutoplay() || !generation.equals(audioGeneration(source))) idle.reset(false);
            if (!idle.complete(attempt, config, System.nanoTime(), failure == null)) return;
            engine.playAutomatic(resolved.track(), messages.text("idle.name"));
            audio = resolved;
            sessions.keySet().forEach(this::sendAudio);
            changed();
        }));
    }
    private void pump() {
        if (engine.automatic() && engine.listeners() == 0) { engine.skip(); audio = null; }
        Entry current = engine.selectNext();
        if (current == null) { audio = null; autoplay(); return; }
        if (!engine.automatic()) idle.reset(false);
        if (engine.isReady() || engine.instance().equals(resolvingInstance)) return;
        audio = null;
        if (prefetchedAudio != null && prefetchedEntryId.equals(current.entryId)) {
            ResolvedAudio cached = prefetchedAudio;
            clearPrefetchedAudio();
            if (fresh(cached, current)) {
                audio = cached.audio; engine.ready(); sessions.keySet().forEach(this::sendAudio); return;
            }
        }
        String expected = engine.instance(); resolvingInstance = expected;
        CompletableFuture.supplyAsync(() -> resolve(current.track.ref()), io).whenComplete((resolved, failure) -> submit(() -> {
            if (!engine.instance().equals(expected)) return;
            resolvingInstance = "";
            if (failure != null) {
                sessions.keySet().forEach(id -> tell(id, "audio.failed", "song", current.track.name, "reason", messages.translated(reason(failure), false)));
                engine.skip(); audio = null;
            } else { audio = resolved; engine.ready(); sessions.keySet().forEach(this::sendAudio); }
            changed();
        }));
    }
    private void prefetchNext() {
        Entry current = engine.current();
        Entry next = engine.queue().isEmpty() ? null : engine.queue().get(0);
        if (prefetchedAudio != null && (next == null || !prefetchedEntryId.equals(next.entryId) || !fresh(prefetchedAudio, next)))
            clearPrefetchedAudio();
        PrefetchRequest expected = current == null || next == null ? null :
                new PrefetchRequest(engine.instance(), next.entryId, audioGeneration(next.track.ref().source));
        if (prefetchRequest != null && !prefetchRequest.equals(expected)) prefetchRequest = null;
        if (current == null || next == null || expected == null || !engine.isReady() || engine.paused() || engine.listeners() == 0
                || current.track.durationMs - engine.position() > PREFETCH_WINDOW_MS) return;
        if (prefetchedEntryId.equals(next.entryId) || expected.equals(prefetchRequest)
                || !prefetchRetry.ready(next.entryId, System.nanoTime())) return;
        prefetchRequest = expected;
        CompletableFuture.supplyAsync(() -> resolve(next.track.ref()), io).whenComplete((resolved, failure) -> submit(() -> {
            if (!expected.equals(prefetchRequest)) return;
            prefetchRequest = null;
            if (!engine.instance().equals(expected.instance()) || engine.current() == null
                    || engine.queue().isEmpty() || !engine.queue().get(0).entryId.equals(expected.entryId())) return;
            if (!expected.accountGeneration.equals(audioGeneration(next.track.ref().source))) return;
            if (failure != null) { prefetchRetry.failed(System.nanoTime()); return; }
            prefetchedAudio = new ResolvedAudio(resolved, System.nanoTime(), expected.accountGeneration);
            prefetchedEntryId = expected.entryId();
            for (UUID id : sessions.keySet()) sendPrefetchAudio(id, expected, resolved);
        }));
    }
    private void sendPrefetchAudio(UUID id, PrefetchRequest request, MusicProvider.Audio source) {
        if (!engine.subscribed(id.toString())) return;
        JsonObject body = new JsonObject();
        body.addProperty("instance", request.instance()); body.addProperty("revision", engine.revision());
        body.addProperty("queueRevision", engine.queueRevision());
        body.addProperty("entryId", request.entryId()); body.add("track", GSON.toJsonTree(source.track()));
        body.addProperty("url", source.url()); send(id, "prefetchAudio", "", body);
    }
    private void clearPrefetchedAudio() {
        prefetchedAudio = null; prefetchedEntryId = "";
    }
    private void refreshAudio(Peer peer, String rid, String instance) {
        if (!engine.subscribed(peer.id().toString()) || !engine.instance().equals(instance) || engine.current() == null) return;
        Session session = sessions.get(peer.id());
        String retry = "audio:" + instance;
        if (session.results.containsKey(retry) || session.pending.contains(retry)) return;
        session.pending.add(retry);
        SongRef id = engine.current().track.ref();
        CompletableFuture.supplyAsync(() -> resolve(id), io).whenComplete((resolved, failure) -> submit(() -> {
            if (sessions.get(peer.id()) != session) return;
            session.pending.remove(retry); remember(session, retry, new JsonObject());
            if (!engine.instance().equals(instance) || !engine.subscribed(peer.id().toString())) return;
            if (failure != null) result(peer, rid, false, reason(failure));
            else sendAudio(peer.id(), resolved, true);
        }));
    }
    private void sendAudio(UUID id) { if (audio != null) sendAudio(id, audio, false); }
    private void sendAudio(UUID id, MusicProvider.Audio source, boolean refresh) {
        if (!engine.subscribed(id.toString()) || engine.current() == null) return;
        JsonObject body = engine.state();
        body.addProperty("url", source.url()); body.addProperty("lrc", source.lrc()); body.addProperty("yrc", source.yrc());
        body.addProperty("refresh", refresh); send(id, "audio", "", body);
    }
    private void snapshot(UUID id, String rid, long sentNanos) {
        JsonObject body = engine.state(); body.addProperty("serverId", config.serverId());
        body.addProperty("subscribed", engine.subscribed(id.toString())); body.addProperty("sentNanos", sentNanos);
        Session session = sessions.get(id);
        if (session != null && session.accountSharing && (!session.compactSnapshots || session.accountsSent != accountRevision)) {
            JsonArray states = accounts.snapshot(id, session.peer.admin());
            if (provider.sources().contains("kugou")) {
                String generation = KugouAccount.generation(directory);
                String state = KugouAccount.state(directory);
                KugouAccount.Owner owner = KugouAccount.owner(directory);
                boolean own = owner != null && owner.playerId().equals(id.toString());
                boolean busy = logins.busy("kugou");
                JsonObject kugou = new JsonObject();
                kugou.addProperty("source", "kugou");
                kugou.addProperty("generation", generation);
                kugou.addProperty("state", state);
                kugou.addProperty("contributorName", owner == null ? "" : owner.playerName());
                kugou.addProperty("ownContribution", own);
                kugou.addProperty("canShare", !busy && !"valid".equals(state));
                kugou.addProperty("canRemove", !busy && !"missing".equals(state) && (session.peer.admin() || own));
                kugou.addProperty("free", own && "valid".equals(state));
                kugou.addProperty("graceRemainingMs", 0);
                kugou.addProperty("busy", busy);
                states.add(kugou);
            }
            for (JsonElement item : states) {
                JsonObject row = item.getAsJsonObject();
                if (logins.busy(string(row, "source", ""))) { row.addProperty("busy", true); row.addProperty("canShare", false); }
            }
            body.add("accounts", states);
            session.accountsSent = accountRevision;
        }
        send(id, "snapshot", rid, body);
    }
    private void queuePage(UUID id, String rid, int requestedPage) {
        int page = Math.max(0, Math.min(requestedPage, Math.max(0, (engine.queue().size() - 1) / PAGE_SIZE)));
        int from = page * PAGE_SIZE, to = Math.min(from + PAGE_SIZE, engine.queue().size());
        JsonObject body = new JsonObject(); body.addProperty("page", page); body.addProperty("total", engine.queue().size());
        body.addProperty("revision", engine.revision()); body.addProperty("hasNext", to < engine.queue().size());
        body.addProperty("queueRevision", engine.queueRevision());
        body.addProperty("beforePageMs", engine.beforePageMs(from));
        body.add("entries", GSON.toJsonTree(engine.queue().subList(from, to))); send(id, "queuePage", rid, body);
    }
    private void historyPage(UUID id, String rid, int requestedPage) {
        int total = engine.history().size();
        int page = Math.clamp(requestedPage, 0, Math.max(0, (total - 1) / PAGE_SIZE));
        int from = page * PAGE_SIZE, to = Math.min(from + PAGE_SIZE, total);
        JsonObject body = new JsonObject();
        body.addProperty("page", page); body.addProperty("total", total);
        body.addProperty("historyRevision", engine.historyRevision());
        body.add("entries", GSON.toJsonTree(engine.history().subList(from, to)));
        send(id, "historyPage", rid, body);
    }
    private void accountsChanged() {
        accountRevision++;
        queueBroadcast();
    }
    private void queueBroadcast() {
        if (broadcastQueued) return;
        broadcastQueued = true;
        submit(() -> { broadcastQueued = false; broadcast(false); });
    }
    private void broadcast(boolean periodic) {
        if (lastBroadcastRevision != engine.revision())
            commandState = new MusicCommands.Snapshot(engine.queue().stream().map(e -> new MusicCommands.QueueItem(e.entryId, e.requesterId)).toList(), engine.instance(), engine.history().size());
        for (var entry : sessions.entrySet()) {
            UUID id = entry.getKey();
            Session session = entry.getValue();
            if (session.compactSnapshots) {
                if (periodic && (!engine.isReady() || engine.paused() || !engine.subscribed(id.toString()))) continue;
                if (!periodic && lastBroadcastRevision == engine.revision()
                        && (!session.accountSharing || session.accountsSent == accountRevision)) continue;
            }
            snapshot(id, "", 0);
        }
        lastBroadcastRevision = engine.revision();
    }
    private void changed() { pump(); prefetchNext(); queueBroadcast(); persist(false); }
    private void result(Peer peer, String rid, boolean ok, String text) {
        result(peer, rid, ok, text, messages.translated(text, ok), null);
    }
    private void result(Peer peer, String rid, boolean ok, String text, Component chat) {
        result(peer, rid, ok, text, chat, null);
    }
    private void result(Peer peer, String rid, boolean ok, String text, Component chat, JsonObject extra) {
        Session session = sessions.get(peer.id());
        JsonObject body = new JsonObject(); body.addProperty("ok", ok); body.addProperty("message", text);
        if (extra != null) for (var entry : extra.entrySet()) body.add(entry.getKey(), entry.getValue());
        if (session != null) { session.pending.remove(rid); remember(session, rid, body); send(peer.id(), "result", rid, body); }
        if (rid.startsWith("cmd:") || session == null) if (!text.isEmpty()) endpoint.notice(peer.id(), chat);
    }
    private void remember(Session session, String rid, JsonObject result) {
        session.results.put(rid, result);
        while (session.results.size() > 128) session.results.remove(session.results.keySet().iterator().next());
    }
    private void send(UUID id, String type, String rid, JsonObject body) {
        body.addProperty("serverId", config.serverId());
        if (!closed.get()) endpoint.send(id, MusicProtocol.frames(MusicProtocol.message(type, rid, body)));
    }
    public List<String> suggest(Peer peer, String[] args, MusicCommands.Mode mode) {
        return closed.get() ? List.of() : MusicCommands.suggest(peer, mode, args, commandState);
    }
    public void command(Peer peer, String[] args) { command(peer, args, MusicCommands.Mode.FOLIA); }
    public void command(Peer peer, String[] args, MusicCommands.Mode mode) {
        submit(() -> {
            String cmd = MusicCommands.name(args);
            String rid = "cmd:" + UUID.randomUUID();
            try {
                if (cmd.equals("payment") && (mode == MusicCommands.Mode.VELOCITY || mode == MusicCommands.Mode.FABRIC))
                    throw messages.failure("command.backend");
                if (!MusicCommands.known(cmd, mode)) throw messages.failure("command.unknown");
                if (!MusicCommands.allowed(peer, cmd, mode)) throw messages.failure("command.denied");
                switch (cmd) {
                    case "open" -> {
                        if (args.length != 1) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        Session session = sessions.get(peer.id());
                        if (session == null || !session.greeted) { tell(peer.id(), "join.client-missing"); return; }
                        if (!session.openMenu) { tell(peer.id(), "open.client-update"); return; }
                        JsonObject body = new JsonObject();
                        body.addProperty("epoch", epoch);
                        send(peer.id(), "openMenu", "", body);
                    }
                    case "join" -> {
                        if (args.length != 1) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        joinFromChat(peer);
                    }
                    case "help" -> {
                        if (args.length > 2) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        endpoint.chat(peer.id(), MusicCommands.help(messages, peer, mode, args.length == 2 ? args[1] : ""));
                    }
                    case "reload" -> {
                        if (args.length != 1) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        reload(peer);
                    }
                    case "login" -> loginCommand(peer, args);
                    case "queue" -> {
                        if (args.length > 2) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        int page = args.length == 2 ? Integer.parseInt(args[1]) - 1 : 0;
                        int pages = Math.max(1, (engine.queue().size() + PAGE_SIZE - 1) / PAGE_SIZE);
                        if (page < 0 || page >= pages) throw messages.failure("queue.invalid-page", "pages", pages);
                        tell(peer.id(), engine.current() == null ? "queue.empty" : "queue.current", "song", engine.current() == null ? "" : engine.current().track.name);
                        tell(peer.id(), "queue.heading", "page", page + 1, "pages", pages, "count", engine.queue().size());
                        int from = page * PAGE_SIZE;
                        long wait = engine.waitMs(from);
                        for (int i = from; i < Math.min(from + PAGE_SIZE, engine.queue().size()); i++) {
                            Entry entry = engine.queue().get(i);
                            endpoint.notice(peer.id(), messages.render("queue.row", "entry", entry.entryId, "song", entry.track.name, "player", entry.requesterName)
                                    .append(Component.space()).append(messages.render(engine.paused() ? "queue.wait-paused" : "queue.wait", "time", formatWait(wait))));
                            wait += entry.track.durationMs;
                        }
                    }
                    case "history" -> {
                        if (args.length > 2) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        int page = args.length == 2 ? Integer.parseInt(args[1]) - 1 : 0;
                        endpoint.chat(peer.id(), MusicChat.history(messages, peer, engine.history(), page));
                    }
                    case "clearhistory" -> {
                        if (args.length != 1) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        int cleared = engine.clearHistory();
                        if (cleared > 0) changed();
                        tell(peer.id(), "history.cleared", "count", cleared);
                    }
                    case "diagnose" -> {
                        if (args.length != 1) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        diagnose(peer);
                    }
                    case "request" -> {
                        if (args.length != 2 && args.length != 3) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        quote(peer, rid, new SongRef(args.length == 3 ? args[1].toLowerCase(Locale.ROOT) : "netease", args[args.length - 1]));
                    }
                    case "withdraw" -> { if (args.length != 2) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd)); engine.remove(peer.id().toString(), args[1], false); changed(); result(peer, rid, true, messages.text("queue.withdrawn"), messages.render("queue.withdrawn")); }
                    case "vote" -> {
                        if (args.length > 2) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        vote(peer, rid, args.length == 2 ? args[1] : "");
                    }
                    case "search" -> {
                        if (args.length < 2) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        boolean explicitSource = args.length >= 3 && Set.of("netease", "qq", "kugou").contains(args[1].toLowerCase(Locale.ROOT));
                        startChatSearch(peer, explicitSource ? args[1].toLowerCase(Locale.ROOT) : "netease",
                                String.join(" ", Arrays.copyOfRange(args, explicitSource ? 2 : 1, args.length)));
                    }
                    case "searchpage" -> {
                        if (args.length < 2 || args.length > 3) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        chatSearchPage(peer, Integer.parseInt(args[1]) - 1, args.length == 3 ? args[2] : "");
                    }
                    case "skip", "pause", "resume", "clear", "remove" -> {
                        if (args.length != (cmd.equals("remove") ? 2 : 1)) throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, cmd));
                        switch (cmd) {
                            case "skip" -> {
                                if (engine.current() == null) idle.reset(false);
                                if (engine.current() != null) tellListeners(messages.render("admin.skipped", "song", engine.current().track.name)
                                        .append(Component.space()).append(messages.render("admin.actor", "player", peer.name())));
                                engine.skip(); audio = null;
                            }
                            case "pause" -> engine.pause(true);
                            case "resume" -> engine.pause(false);
                            case "clear" -> { idle.reset(false); engine.clear(); audio = null; }
                            case "remove" -> engine.remove(peer.id().toString(), args[1], true);
                        }
                        changed(); tell(peer.id(), "admin.updated");
                    }
                    default -> tell(peer.id(), "command.backend");
                }
            } catch (NumberFormatException e) {
                Component content = messages.render("command.number", "usage", MusicCommands.usage(messages, cmd));
                result(peer, rid, false, MusicChat.plain(content), content);
            } catch (MusicMessages.Failure e) { result(peer, rid, false, e.getMessage(), e.render(messages)); }
            catch (Exception e) { result(peer, rid, false, reason(e)); }
        });
    }
    private void diagnose(Peer peer) {
        List<Component> lines = new ArrayList<>();
        lines.add(MusicChat.title(messages, "diagnose.title"));
        String playback = engine.paused() ? "paused" : engine.current() == null ? "idle"
                : engine.automatic() ? "automatic" : engine.isReady() ? "playing" : "loading";
        lines.add(messages.render("diagnose.queue", "status", messages.render("diagnose." + playback),
                "listeners", engine.listeners(), "size", engine.queue().size(),
                "limit", config.queueLimit() < 0 ? messages.render("diagnose.unlimited") : config.queueLimit(),
                "wait", formatWait(engine.waitMs(engine.queue().size())), "history", engine.history().size()));
        lines.add(messages.render("diagnose.storage", "mode", messages.render(store.recovering() ? "diagnose.recovery" : "diagnose.normal"),
                "write", messages.render(lastWrite.isCompletedExceptionally() ? "diagnose.failure" : lastWrite.isDone() ? "diagnose.success" : "diagnose.processing"),
                "backup", messages.render(store.recovering() ? "diagnose.paused" : store.backupFailed() ? "diagnose.failure" : "diagnose.normal")));
        lines.add(messages.render("diagnose.playlist", "size", config.idlePlaylist().size(), "failures", idle.failures()));
        lines.add(purchase == null ? messages.render("diagnose.no-payment") : messages.render("diagnose.payment",
                "status", messages.render("diagnose." + paymentState),
                "seconds", Math.max(0, (System.currentTimeMillis() - purchase.payment.createdAt()) / 1000)));
        for (JsonElement item : accounts.snapshot(peer.id(), true)) {
            JsonObject row = item.getAsJsonObject();
            String source = string(row, "source", "");
            SourceSample sample = samples.get(source);
            Component latency = sample == null ? messages.render("diagnose.no-sample") : messages.render("diagnose.latency",
                    "operation", messages.render(sample.search ? "diagnose.search" : "diagnose.resolve"),
                    "status", messages.render(sample.success ? "diagnose.success" : "diagnose.failure"),
                    "ms", sample.elapsedMs, "seconds", TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - sample.at));
            lines.add(messages.render("diagnose.source", "source", messages.render("source." + source),
                    "state", messages.render("diagnose.account." + string(row, "state", "checking")), "latency", latency));
        }
        endpoint.chat(peer.id(), List.copyOf(lines));
    }
    private record Reload(ServerConfig config, MusicMessages messages) {}
    private void loginCommand(Peer peer, String[] args) {
        if (!peer.admin()) throw messages.failure("command.denied");
        if (peer.id().equals(CONSOLE)) throw messages.failure("login.player-only");
        if (args.length == 2 && Set.of("netease", "qq", "kugou").contains(args[1])) {
            Session session = sessions.get(peer.id());
            if (session == null || !session.serverLogin) throw messages.failure("login.client-required");
            session.peer = peer;
            welcome(peer, "");
            logins.start(new ServerLogins.Request(peer.id(), peer.name(), args[1], false,
                    "kugou".equals(args[1]) ? KugouAccount.generation(directory) : accounts.generation(args[1])));
            return;
        }
        if ((args.length == 2 || args.length == 3) && args[1].equals("cancel")) {
            String source = args.length == 3 ? args[2] : "";
            if (!source.isEmpty()) ServerCookies.path(directory, source);
            logins.cancel(peer.id(), source, ""); tell(peer.id(), "login.cancelled"); return;
        }
        if ((args.length == 2 || args.length == 3) && args[1].equals("status")) {
            List<String> sources = args.length == 3 ? List.of(args[2]) : provider.sources();
            sources.forEach(source -> ServerCookies.path(directory, source));
            CompletableFuture.supplyAsync(() -> sources.stream().map(source -> {
                try {
                    boolean present = "kugou".equals(source) ? KugouAccount.exists(directory)
                            : !ServerCookies.load(directory, source).getCookieStore().getCookies().isEmpty();
                    return Map.entry(source, present ? "login.configured" : "login.missing");
                } catch (Exception e) { return Map.entry(source, "login.invalid"); }
            }).toList(), io).thenAccept(states -> submit(() -> states.forEach(state -> tell(peer.id(), state.getValue(), "source", messages.render("source." + state.getKey())))));
            return;
        }
        throw messages.failure("command.usage", "usage", MusicCommands.usage(messages, "login"));
    }
    private void reload(Peer peer) {
        if (reloading) { tell(peer.id(), "reload.busy"); return; }
        reloading = true;
        logins.cancelAll();
        ServerConfig previous = config;
        tell(peer.id(), "reload.loading");
        CompletableFuture.supplyAsync(() -> {
            try {
                MusicMessages language = MusicMessages.load(directory);
                return new Reload(ServerConfig.load(directory, previous, paidRequests), language);
            }
            catch (Exception e) { throw new CompletionException(e); }
        }, disk).whenComplete((loaded, error) -> submit(() -> {
            reloading = false;
            if (error != null) { tell(peer.id(), "reload.failed", "reason", reason(error)); return; }
            ServerConfig next = loaded.config;
            messages = loaded.messages;
            config = next;
            boolean playlistChanged = !previous.idlePlaylist().equals(next.idlePlaylist());
            idle.reset(playlistChanged);
            if (playlistChanged && engine.automatic()) { engine.skip(); audio = null; }
            engine.configure(next.playerLimit(), next.queueLimit(), next.cooldownSeconds());
            boolean priceChanged = previous.requestFeeEnabled() != next.requestFeeEnabled()
                    || previous.requestFeeAmount().compareTo(next.requestFeeAmount()) != 0 || !previous.currencyName().equals(next.currencyName());
            for (Session session : sessions.values()) {
                if (priceChanged && session.quote != null) {
                    session.quote = null;
                    tell(session.peer.id(), "reload.pricing");
                }
                welcome(session.peer, "");
            }
            changed();
            tell(peer.id(), "reload.success");
        }));
    }
    private CompletionStage<Void> persist(boolean checkpointProgress) {
        Checkpoint checkpoint = new Checkpoint(engine.queueRevision(), engine.historyRevision(), engine.instance(), engine.paused(), engine.isReady(), purchase);
        boolean changed = !checkpoint.equals(lastCheckpoint) || lastWrite.isCompletedExceptionally();
        if (!changed
                && (!checkpointProgress || engine.position() == lastCheckpointPosition)) return lastWrite;

        JsonObject state = engine.save(); state.add("pendingPurchase", GSON.toJsonTree(purchase));
        String data = GSON.toJson(state);
        CompletableFuture<Void> saved = new CompletableFuture<>();
        // Only the queue executor owns these fields. Payment waits on the actual disk write, including retries.
        lastCheckpoint = checkpoint;
        lastCheckpointPosition = state.get("positionMs").getAsLong();
        lastWrite = saved;
        if (!disk.isShutdown()) disk.execute(() -> {
            try {
                store.write(data, changed); saved.complete(null);
            } catch (Exception e) { saved.completeExceptionally(e); endpoint.log("Could not save the music queue", e); }
        });
        else saved.completeExceptionally(new IllegalStateException("The music server is stopping"));
        return saved;
    }
    private void submit(Runnable task) { if (!closed.get()) try { owner.execute(() -> guarded(task)); } catch (RejectedExecutionException ignored) {} }
    private void guarded(Runnable task) { if (!closed.get()) try { task.run(); } catch (Exception e) { endpoint.log("Music operation failed", e); } }
    private static String reason(Throwable e) {
        while (e.getCause() != null && (e instanceof CompletionException || e instanceof ExecutionException)) e = e.getCause();
        String message = e.getMessage();
        if (message == null || message.isBlank()) return e.getClass().getSimpleName();
        if (message.length() > 200 || message.indexOf('\r') >= 0 || message.indexOf('\n') >= 0
                || message.contains("://") || message.contains("\\") || message.contains("/")
                || message.toLowerCase(Locale.ROOT).contains("cookie")
                || message.toLowerCase(Locale.ROOT).contains("token")
                || message.toLowerCase(Locale.ROOT).contains("secret")) {
            return "The music operation failed. Check the server log for details.";
        }
        return message;
    }
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        owner.execute(() -> {
            persist(true); sessions.clear(); chatSearches.clear(); requests.clear(); receipts.clear(); activeBatches.clear();
            disk.execute(() -> termination.complete(null)); disk.shutdown();
        });
        owner.shutdown(); accounts.close(); logins.close(); provider.close(); searches.shutdownNow(); io.shutdownNow(); batches.shutdownNow(); decoders.clear(); ingress.close();
    }
    public CompletionStage<Void> termination() { return termination; }
}
