package me.sorihiko.dango.server;

import com.google.gson.*;
import me.sorihiko.dango.protocol.MusicProtocol;
import me.sorihiko.dango.music.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated synthetic balances and music; no real account or economy provider is used. */
class RequestFeeTest {
    @TempDir Path directory;
    private final List<JsonObject> messages = new CopyOnWriteArrayList<>();
    private final List<Component> chat = new CopyOnWriteArrayList<>();
    private final List<Component> announcements = new CopyOnWriteArrayList<>();
    private final List<Throwable> errors = new CopyOnWriteArrayList<>();
    private final MusicServer.Peer player = new MusicServer.Peer(UUID.randomUUID(), "Synthetic payer", true, true, true, false);
    private final List<EconomyService.Payment> payments = new CopyOnWriteArrayList<>();
    private final Set<String> withdrawals = ConcurrentHashMap.newKeySet();
    private volatile EconomyService.Result receipt = EconomyService.Result.paid();
    private CompletableFuture<EconomyService.Result> delayed;
    private volatile String route = "fixture-backend-a";
    private MusicServer server;
    private volatile AccountMembership.Result membership = new AccountMembership.Result(AccountMembership.Status.VALID, "123", System.currentTimeMillis() + 3_600_000);
    private volatile Runnable onResolve = () -> {};
    private final EconomyService economy = new EconomyService() {
        @Override public String route(UUID id) { return route; }
        @Override public CompletionStage<Result> charge(Payment payment) {
            payments.add(payment);
            if (receipt.status() != Status.REJECTED) withdrawals.add(payment.id());
            return delayed != null ? delayed : CompletableFuture.completedFuture(receipt);
        }
    };
    private final MusicProvider provider = new MusicProvider() {
        @Override public List<String> sources() { return List.of("netease", "qq"); }
        @Override public Audio resolve(MusicProtocol.SongRef song) {
            if (song.source.equals("netease")) return resolve(Long.parseLong(song.nativeId));
            return new Audio(new MusicProtocol.Track(song, "Synthetic QQ paid song", List.of("Fixture artist"), 180000, ""),
                    "https://example.invalid/synthetic-qq.mp3", "", "");
        }
        @Override public Search search(String query, int page, int pageSize) { return new Search(List.of(track(101)), false); }
        @Override public Audio resolve(long id) {
            if (id == 404) throw new IllegalArgumentException("Synthetic unavailable song");
            onResolve.run();
            return new Audio(track(id), "https://example.invalid/synthetic-fee-test.mp3", "", "");
        }
    };
    private static MusicProtocol.Track track(long id) { return new MusicProtocol.Track(id, "Synthetic paid song " + id, List.of("Fixture artist"), 180000, ""); }
    private void start(boolean paid) throws Exception {
        start(paid, false);
    }
    private void start(boolean paid, boolean sharing) throws Exception {
        start(paid, sharing, List.of());
    }
    private void start(boolean paid, boolean sharing, List<MusicProtocol.SongRef> playlist) throws Exception {
        MusicProtocol.Assembler assembler = new MusicProtocol.Assembler();
        var endpoint = new MusicServer.Endpoint() {
            @Override public void send(UUID id, List<byte[]> frames) {
                try {
                    for (byte[] frame : frames) {
                        JsonObject m = assembler.accept(frame);
                        if (m != null) messages.add(m);
                    }
                }
                catch (Exception e) { errors.add(e); }
            }
            @Override public void tell(UUID id, String text) {}
            @Override public void chat(UUID id, List<Component> lines) { chat.addAll(lines); }
            @Override public void announce(Component content) { announcements.add(content); }
            @Override public void votePrompt(UUID id, String text, String command) {}
            @Override public void log(String text, Throwable error) { errors.add(error); }
        };
        server = new MusicServer(directory, new ServerConfig("synthetic-network", "Fixture", 3, 100, 0, 1,
                paid, new BigDecimal("12.50"), "KU\u5e01", false, "", playlist, 0), provider, endpoint, economy, MusicMessages.defaults(),
                account -> membership, source -> new ProviderQrLogin() {
                    @Override public NativeAccount run(Observer observer) { return ServerAccountsTest.account(source, "synthetic-sharing-cookie"); }
                    @Override public void close() {}
                }, System::currentTimeMillis);
        JsonObject hello = new JsonObject();
        hello.addProperty("multiSource", true);
        hello.addProperty("serverLogin", sharing);
        hello.addProperty("accountSharing", sharing);
        send("hello", hello);
        send("subscribe", new JsonObject());
        await(() -> !of("snapshot").isEmpty() && last("snapshot").get("subscribed").getAsBoolean());
    }
    @AfterEach void stop() throws Exception {
        if (server != null) {
            server.close();
            server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        assertTrue(errors.isEmpty(), errors.toString());
    }
    private String send(String type, JsonObject body) {
        String rid = UUID.randomUUID().toString();
        send(type, rid, body);
        return rid;
    }
    private void send(String type, String rid, JsonObject body) {
        for (byte[] bytes : MusicProtocol.frames(MusicProtocol.message(type, rid, body))) server.receive(player, bytes);
    }
    private List<JsonObject> of(String type) { return messages.stream().filter(m -> m.get("type").getAsString().equals(type)).toList(); }
    private JsonObject last(String type) { return of(type).getLast().getAsJsonObject("body"); }
    private void await(BooleanSupplier condition) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < until) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "Expected synthetic payment event was not received");
    }
    private String quote(long songId) throws Exception {
        int count = of("requestQuote").size();
        JsonObject body = new JsonObject();
        body.addProperty("songId", songId);
        send("quoteRequest", body);
        await(() -> of("requestQuote").size() > count);
        return last("requestQuote").get("quoteId").getAsString();
    }
    private JsonObject confirmation(String quote) {
        JsonObject body = new JsonObject();
        body.addProperty("quoteId", quote);
        return body;
    }
    private void awaitResult(String rid) throws Exception { await(() -> of("result").stream().anyMatch(m -> m.get("requestId").getAsString().equals(rid))); }
    private JsonObject account(String source) {
        return last("snapshot").getAsJsonArray("accounts").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(row -> row.get("source").getAsString().equals(source)).findFirst().orElseThrow();
    }
    private void contribute(String source) throws Exception {
        await(() -> account(source).get("canShare").getAsBoolean());
        JsonObject body = new JsonObject();
        body.addProperty("source", source);
        body.addProperty("generation", account(source).get("generation").getAsString());
        send("contributeAccount", body);
        await(() -> !of("serverLogin").isEmpty() && last("serverLogin").get("state").getAsString().equals("success"));
        await(() -> account(source).get("free").getAsBoolean());
    }
    @Test void automaticSongIsFreeAndOnlyYieldsAfterPaymentSucceeds() throws Exception {
        start(true, false, List.of(new MusicProtocol.SongRef("netease", "88")));
        await(() -> !of("audio").isEmpty());
        assertTrue(last("audio").get("automatic").getAsBoolean());
        assertTrue(announcements.isEmpty());
        assertTrue(payments.isEmpty());
        String first = quote(101);
        receipt = EconomyService.Result.rejected("Synthetic insufficient balance");
        awaitResult(send("confirmRequest", confirmation(first)));
        assertEquals(1, of("audio").size());
        assertTrue(announcements.isEmpty());
        receipt = EconomyService.Result.paid();
        delayed = new CompletableFuture<>();
        send("confirmRequest", confirmation(quote(101)));
        await(() -> payments.size() == 2);
        assertTrue(last("snapshot").get("automatic").getAsBoolean());
        delayed.complete(EconomyService.Result.paid());
        await(() -> of("audio").size() == 2);
        assertFalse(last("audio").get("automatic").getAsBoolean());
        assertEquals(101, last("audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsLong());
        assertEquals(1, announcements.size());
        assertEquals(1, withdrawals.size());
        send("history", new JsonObject());
        await(() -> !of("historyPage").isEmpty());
        assertTrue(last("historyPage").getAsJsonArray("entries").get(0).getAsJsonObject().get("automatic").getAsBoolean());
    }
    @Test void historyReRequestStillRequiresANewConfirmationAndAnUncertainPaymentIsReported() throws Exception {
        start(true);
        awaitResult(send("confirmRequest", confirmation(quote(101))));
        server.command(MusicServer.console(), new String[]{"skip"});
        server.command(player, new String[]{"history"});
        await(() -> chat.stream().anyMatch(c -> MusicChat.plain(c).contains("重新点歌")));
        server.command(player, new String[]{"request", "101"});
        await(() -> of("requestQuote").size() == 2);
        assertEquals(1, payments.size());
        assertEquals("12.50", last("requestQuote").get("amount").getAsString());
        receipt = EconomyService.Result.unknown();
        String quoteId = last("requestQuote").get("quoteId").getAsString();
        awaitResult(send("confirmRequest", confirmation(quoteId)));
        server.command(MusicServer.console(), new String[]{"diagnose"});
        await(() -> chat.stream().anyMatch(c -> MusicChat.plain(c).contains("需人工核对")));
        assertEquals(2, payments.size());
        assertFalse(chat.stream().map(MusicChat::plain).anyMatch(text -> text.contains(quoteId)));
    }
    @Test void sharedAccountMakesOnlyItsPlatformFreeAndNeverExposesCredentials() throws Exception {
        start(true, true);
        contribute("netease");
        String free = quote(101);
        assertEquals("0", last("requestQuote").get("amount").getAsString());
        assertEquals("contribution", last("requestQuote").get("discountReason").getAsString());
        String rid = send("confirmRequest", confirmation(free));
        awaitResult(rid);
        assertTrue(payments.isEmpty());
        JsonObject qq = new JsonObject();
        qq.addProperty("source", "qq");
        qq.addProperty("nativeId", "syntheticQqId");
        int count = of("requestQuote").size();
        send("quoteRequest", qq);
        await(() -> of("requestQuote").size() > count);
        assertEquals("12.50", last("requestQuote").get("amount").getAsString());
        String paid = send("confirmRequest", confirmation(last("requestQuote").get("quoteId").getAsString()));
        awaitResult(paid);
        assertEquals(1, payments.size());
        assertFalse(messages.toString().contains("synthetic-sharing-cookie"));
    }
    @Test void lostEligibilityBeforeConfirmationRequotesWithoutAutomaticCharging() throws Exception {
        start(true, true);
        contribute("netease");
        String free = quote(101);
        int count = of("requestQuote").size();
        membership = new AccountMembership.Result(AccountMembership.Status.NON_MEMBER, "123", 0);
        JsonObject original = confirmation(free);
        String rid = send("confirmRequest", original);
        awaitResult(rid);
        assertEquals(count + 1, of("requestQuote").size());
        assertTrue(last("requestQuote").get("updated").getAsBoolean());
        assertEquals("12.50", last("requestQuote").get("amount").getAsString());
        assertTrue(payments.isEmpty());
        send("confirmRequest", rid, original);
        awaitResult(rid);
        assertTrue(payments.isEmpty());
        String accepted = send("confirmRequest", confirmation(last("requestQuote").get("quoteId").getAsString()));
        awaitResult(accepted);
        assertEquals(1, payments.size());
    }
    @Test void lossDuringAudioResolutionIsCheckedBeforeEnqueue() throws Exception {
        start(true, true);
        contribute("netease");
        String free = quote(101);
        onResolve = () -> membership = AccountMembership.Result.invalid();
        String rid = send("confirmRequest", confirmation(free));
        awaitResult(rid);
        assertTrue(last("requestQuote").get("updated").getAsBoolean());
        assertTrue(payments.isEmpty());
        assertTrue(of("audio").isEmpty());
    }
    @Test void newContributionAlsoRequotesAnExistingPaidConfirmationToZero() throws Exception {
        start(true, true);
        String paid = quote(101);
        contribute("netease");
        String rid = send("confirmRequest", confirmation(paid));
        awaitResult(rid);
        assertEquals("0", last("requestQuote").get("amount").getAsString());
        assertTrue(payments.isEmpty());
    }

    @Test void searchAndCancelledQuotesAreFreeAndConfirmedRequestsChargeOnce() throws Exception {
        start(true);
        JsonObject query = new JsonObject();
        query.addProperty("query", "synthetic");
        send("search", query);
        await(() -> !of("searchResults").isEmpty());
        assertTrue(payments.isEmpty());
        String cancelled = quote(101);
        assertEquals("12.50", last("requestQuote").get("amount").getAsString());
        assertEquals("KU\u5e01", last("requestQuote").get("currencyName").getAsString());
        String cancel = send("cancelRequest", confirmation(cancelled));
        awaitResult(cancel);
        assertTrue(payments.isEmpty());
        assertTrue(announcements.isEmpty());
        JsonObject confirm = confirmation(quote(101));
        String rid = send("confirmRequest", confirm);
        awaitResult(rid);
        await(() -> !of("audio").isEmpty());
        send("confirmRequest", rid, confirm);
        String ping = send("ping", new JsonObject());
        await(() -> of("snapshot").stream().anyMatch(m -> m.get("requestId").getAsString().equals(ping)));
        assertEquals(1, payments.size());
        assertEquals(new BigDecimal("12.50"), payments.getFirst().amount());
        assertEquals(1, announcements.size());
    }
    @Test void qqQuoteKeepsItsSourceThroughChargeAndRestart() throws Exception {
        start(true);
        JsonObject hello = new JsonObject();
        hello.addProperty("multiSource", true);
        send("hello", hello);
        JsonObject song = new JsonObject();
        MusicProtocol.songFields(song, new MusicProtocol.SongRef("qq", "001FixtureMID"));
        send("quoteRequest", song);
        await(() -> !of("requestQuote").isEmpty());
        assertEquals("qq", last("requestQuote").get("source").getAsString());
        assertEquals("001FixtureMID", last("requestQuote").get("nativeId").getAsString());
        assertTrue(payments.isEmpty());
        String quote = last("requestQuote").get("quoteId").getAsString();
        send("confirmRequest", confirmation(quote));
        await(() -> !of("audio").isEmpty());
        assertEquals(1, payments.size());
        assertEquals(new BigDecimal("12.50"), payments.getFirst().amount());
        server.close();
        server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        messages.clear();
        start(true);
        await(() -> !of("audio").isEmpty());
        assertEquals("qq", last("audio").getAsJsonObject("current").getAsJsonObject("track").get("source").getAsString());
        assertEquals(1, payments.size());
    }
    @Test void rejectedPaymentDoesNotQueueOrStartACooldown() throws Exception {
        start(true);
        receipt = EconomyService.Result.rejected("Synthetic insufficient balance");
        String first = send("confirmRequest", confirmation(quote(101)));
        awaitResult(first);
        assertTrue(of("audio").isEmpty());
        assertTrue(withdrawals.isEmpty());
        assertTrue(announcements.isEmpty());
        receipt = EconomyService.Result.paid();
        send("confirmRequest", confirmation(quote(101)));
        await(() -> !of("audio").isEmpty());
        assertEquals(1, withdrawals.size());
        assertEquals(1, announcements.size());
    }
    @Test void aFailedCheckpointMustBeRetriedBeforeCharging() throws Exception {
        start(true);
        String quote = quote(101);
        Path state = directory.resolve("queue.json");
        await(() -> Files.isRegularFile(state));
        Path blocked = Files.createDirectory(directory.resolve("queue.json.tmp"));
        delayed = new CompletableFuture<>();
        try {
            send("confirmRequest", confirmation(quote));
            await(() -> !errors.isEmpty());
            assertTrue(payments.isEmpty());
        } finally {
            Files.delete(blocked);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (payments.isEmpty() && System.nanoTime() < deadline) Thread.sleep(30);
        assertEquals(1, payments.size());
        var saved = JsonParser.parseString(Files.readString(state)).getAsJsonObject();
        assertEquals(payments.getFirst().id(), saved.getAsJsonObject("pendingPurchase").getAsJsonObject("payment").get("id").getAsString());
        delayed.complete(EconomyService.Result.paid());
        await(() -> !of("audio").isEmpty());
        assertTrue(errors.stream().allMatch(java.io.IOException.class::isInstance), errors.toString());
        errors.clear();
    }
    @Test void unavailableSongNeverReachesTheEconomy() throws Exception {
        start(true);
        String rid = send("confirmRequest", confirmation(quote(404)));
        awaitResult(rid);
        assertFalse(last("result").get("ok").getAsBoolean());
        assertTrue(payments.isEmpty());
        assertTrue(announcements.isEmpty());
    }
    @Test void immediatelyPlayableRequestUsesTheValidatedAudioExactlyOnce() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        onResolve = () -> {
            if (calls.incrementAndGet() > 1) throw new IllegalStateException("Second lookup failed");
        };
        start(true);
        String rid = send("confirmRequest", confirmation(quote(101)));
        awaitResult(rid);
        await(() -> !of("audio").isEmpty() || calls.get() > 1);
        assertEquals(1, calls.get());
        assertEquals(1, payments.size());
        assertEquals(101, last("audio").getAsJsonObject("current").getAsJsonObject("track").get("id").getAsLong());
        server.close();
        server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try (var files = Files.list(directory)) {
            for (Path file : files.filter(p -> p.getFileName().toString().startsWith("queue.")).toList())
                assertFalse(Files.readString(file).contains("example.invalid"));
        }
    }
    @Test void reconnectOnlyReturnsThePayersOwnPendingAndSettledReceipt() throws Exception {
        start(true);
        delayed = new CompletableFuture<>();
        String rid = send("confirmRequest", confirmation(quote(101)));
        await(() -> payments.size() == 1);
        JsonObject hello = new JsonObject();
        hello.addProperty("paymentStatus", true);
        server.disconnect(player.id());
        send("hello", "rejoin-pending", hello);
        await(() -> of("welcome").size() == 2);
        JsonObject pending = last("welcome").getAsJsonObject("payment");
        assertEquals(rid, pending.get("requestId").getAsString());
        assertTrue(pending.get("pending").getAsBoolean());
        server.disconnect(player.id());
        delayed.complete(EconomyService.Result.paid());
        await(() -> announcements.size() == 1);
        var other = new MusicServer.Peer(UUID.randomUUID(), "Other", true, true, true, false);
        for (var frame : MusicProtocol.frames(MusicProtocol.message("hello", "other", hello))) server.receive(other, frame);
        await(() -> of("welcome").size() == 3);
        assertFalse(last("welcome").has("payment"));
        send("hello", "rejoin-settled", hello);
        await(() -> of("welcome").size() == 4);
        JsonObject paid = last("welcome").getAsJsonObject("payment");
        assertEquals(rid, paid.get("requestId").getAsString());
        assertTrue(paid.get("ok").getAsBoolean());
        assertFalse(paid.get("pending").getAsBoolean());
        assertEquals(1, payments.size());
    }
    @Test void duplicateQueuedSongIsRejectedBeforeAnotherPayment() throws Exception {
        start(true);
        send("confirmRequest", confirmation(quote(101)));
        await(() -> !of("audio").isEmpty());
        JsonObject body = new JsonObject();
        body.addProperty("songId", 101);
        String rid = send("quoteRequest", body);
        awaitResult(rid);
        assertEquals(1, payments.size());
        assertFalse(last("result").get("ok").getAsBoolean());
        assertEquals(1, announcements.size());
    }
    @Test void legacyClientGetsAnUpdateMessageWithoutBeingCharged() throws Exception {
        start(true);
        JsonObject body = new JsonObject();
        body.addProperty("songId", 101);
        String rid = send("request", body);
        awaitResult(rid);
        assertTrue(payments.isEmpty());
        assertTrue(last("result").get("message").getAsString().contains("Update MineKU Music"));
    }
    @Test void freeModeStillSupportsConfirmationWithoutAnEconomy() throws Exception {
        start(false);
        String quote = quote(101);
        assertEquals("0", last("requestQuote").get("amount").getAsString());
        send("confirmRequest", confirmation(quote));
        await(() -> !of("audio").isEmpty());
        assertTrue(payments.isEmpty());
        assertEquals(1, announcements.size());
    }
    @Test void clickingChatSearchStillWaitsForClientConfirmation() throws Exception {
        start(true);
        server.command(player, new String[]{"search", "synthetic"});
        await(() -> chat.stream().flatMap(RequestFeeTest::parts).anyMatch(c -> ClickEvent.runCommand("/minekumusic request 101").equals(c.clickEvent())));
        assertTrue(payments.isEmpty());
        assertTrue(of("requestQuote").isEmpty());
        String click = ((ClickEvent.Payload.Text) chat.stream().flatMap(RequestFeeTest::parts)
                .filter(c -> ClickEvent.runCommand("/minekumusic request 101").equals(c.clickEvent()))
                .findFirst().orElseThrow().clickEvent().payload()).value();
        server.command(player, click.substring("/minekumusic ".length()).split(" "));
        await(() -> !of("requestQuote").isEmpty());
        assertTrue(payments.isEmpty());
        assertTrue(announcements.isEmpty());
        send("confirmRequest", confirmation(last("requestQuote").get("quoteId").getAsString()));
        await(() -> !of("audio").isEmpty());
        assertEquals(1, payments.size());
        assertEquals(1, announcements.size());
    }
    private static java.util.stream.Stream<Component> parts(Component component) {
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(component), component.children().stream().flatMap(RequestFeeTest::parts));
    }
    @Test void paidRequestSurvivesLeavingAndKeepsItsOriginalBackend() throws Exception {
        delayed = new CompletableFuture<>();
        start(true);
        send("confirmRequest", confirmation(quote(101)));
        await(() -> !payments.isEmpty());
        assertTrue(announcements.isEmpty());
        server.disconnect(player.id());
        route = "fixture-backend-b";
        delayed.complete(EconomyService.Result.paid());
        send("hello", new JsonObject());
        send("subscribe", new JsonObject());
        await(() -> !of("audio").isEmpty());
        assertEquals("fixture-backend-a", payments.getFirst().backend());
        assertEquals(1, withdrawals.size());
        assertEquals(1, announcements.size());
    }
    @Test void restartRechecksTheSamePaymentAndRestoresTheAcceptedSong() throws Exception {
        receipt = EconomyService.Result.pending();
        start(true);
        String rid = send("confirmRequest", confirmation(quote(101)));
        awaitResult(rid);
        assertTrue(announcements.isEmpty());
        String transaction = payments.getFirst().id();
        server.close();
        server.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
        messages.clear();
        receipt = EconomyService.Result.paid();
        route = "fixture-backend-b";
        start(true);
        await(() -> !of("audio").isEmpty());
        assertEquals(1, withdrawals.size());
        assertEquals(2, payments.size());
        assertEquals(transaction, payments.getLast().id());
        assertEquals("fixture-backend-a", payments.getLast().backend());
        assertEquals(transaction, last("audio").getAsJsonObject("current").get("entryId").getAsString());
        assertEquals(1, announcements.size());
    }
    @Test void reloadKeepsAnAcceptedPaymentAtItsQuotedPriceAndUpdatesNewQuotes() throws Exception {
        delayed = new CompletableFuture<>();
        start(true);
        String first = send("confirmRequest", confirmation(quote(101)));
        await(() -> payments.size() == 1);
        Files.writeString(directory.resolve("config.properties"), "server-id=synthetic-network\nrequest-fee-enabled=true\nrequest-fee-amount=20\ncurrency-name=新版测试币\nrequest-cooldown-seconds=0\n");
        server.command(MusicServer.console(), new String[]{"reload"});
        await(() -> last("welcome").get("requestPrice").getAsString().equals("20"));
        delayed.complete(EconomyService.Result.paid());
        awaitResult(first);
        await(() -> !of("audio").isEmpty());
        assertEquals(1, payments.size());
        assertEquals(new BigDecimal("12.50"), payments.getFirst().amount());
        String next = quote(102);
        assertEquals("20", last("requestQuote").get("amount").getAsString());
        assertEquals("新版测试币", last("requestQuote").get("currencyName").getAsString());
        String second = send("confirmRequest", confirmation(next));
        awaitResult(second);
        assertEquals(2, payments.size());
        assertEquals(2, withdrawals.size());
        assertEquals(0, new BigDecimal("20").compareTo(payments.getLast().amount()));
    }
}
