package me.sorihiko.dango.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import static me.sorihiko.dango.protocol.MusicProtocol.GSON;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static me.sorihiko.dango.server.EconomyService.*;
import static org.junit.jupiter.api.Assertions.*;

class PaymentJournalTest {
    @TempDir Path directory;
    private Payment payment() { return new Payment(UUID.randomUUID().toString(), UUID.randomUUID(), "Synthetic payer", new BigDecimal("10.25"), "fixture-backend", System.currentTimeMillis()); }
    private Result result(CompletionStage<Result> future) throws Exception { return future.toCompletableFuture().get(5, TimeUnit.SECONDS); }
    private void stop(PaymentJournal journal) throws Exception {
        journal.close();
        journal.termination().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test void concurrentRetriesAndRestartUseOneWithdrawal() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Payment payment = payment();
        PaymentJournal journal = new PaymentJournal(directory);
        CompletableFuture<Result> response = new CompletableFuture<>();
        var first = journal.charge(payment, p -> {
            calls.incrementAndGet();
            return response;
        });
        var retry = journal.charge(payment, p -> {
            calls.incrementAndGet();
            return response;
        });
        response.complete(Result.paid());
        assertEquals(Status.PAID, result(first).status());
        assertEquals(Status.PAID, result(retry).status());
        stop(journal);
        PaymentJournal restarted = new PaymentJournal(directory);
        assertEquals(Status.PAID, result(restarted.charge(payment, p -> {
            calls.incrementAndGet();
            return response;
        })).status());
        assertEquals(1, calls.get());
        stop(restarted);
    }
    @Test void interruptedWithdrawalNeedsReviewInsteadOfChargingAgain() throws Exception {
        Payment payment = payment();
        PaymentJournal journal = new PaymentJournal(directory);
        CountDownLatch started = new CountDownLatch(1);
        journal.charge(payment, p -> {
            started.countDown();
            return new CompletableFuture<>();
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        stop(journal);
        AtomicInteger repeated = new AtomicInteger();
        PaymentJournal restarted = new PaymentJournal(directory);
        assertEquals(Status.UNKNOWN, result(restarted.charge(payment, p -> {
            repeated.incrementAndGet();
            return CompletableFuture.completedFuture(Result.paid());
        })).status());
        assertEquals(Status.PAID, result(restarted.reconcile(payment.id(), true)).status());
        assertEquals(Status.PAID, result(restarted.charge(payment, p -> {
            repeated.incrementAndGet();
            return CompletableFuture.completedFuture(Result.paid());
        })).status());
        assertEquals(0, repeated.get());
        stop(restarted);
    }
    @Test void knownRejectionIsRemembered() throws Exception {
        Payment payment = payment();
        PaymentJournal journal = new PaymentJournal(directory);
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < 2; i++) assertEquals(Status.REJECTED, result(journal.charge(payment, p -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(Result.rejected("Synthetic insufficient balance"));
        })).status());
        assertEquals(1, calls.get());
        stop(journal);
    }
    @Test void expiredUndeliveredPaymentDoesNotWithdraw() throws Exception {
        Payment fresh = payment();
        Payment expired = new Payment(fresh.id(), fresh.playerId(), fresh.playerName(), fresh.amount(), fresh.backend(), System.currentTimeMillis() - 180000);
        PaymentJournal journal = new PaymentJournal(directory);
        AtomicInteger calls = new AtomicInteger();
        assertEquals(Status.REJECTED, result(journal.charge(expired, p -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(Result.paid());
        })).status());
        assertEquals(0, calls.get());
        stop(journal);
    }
    @Test void bridgePreservesPaymentAndReceiptAcrossSerialization() {
        EconomyWire wire = new EconomyWire("synthetic-test-bridge-secret-not-a-real-credential");
        EconomyWire.Message request = new EconomyWire.Message("charge", payment(), null);
        assertEquals(request, wire.decode(wire.encode(request)));
        EconomyWire.Message response = new EconomyWire.Message("receipt", request.payment(), Result.paid());
        assertEquals(response, wire.decode(wire.encode(response)));
    }
    @Test void legacySnapshotIsReadAndNewRecordsAreOnlyAppended() throws Exception {
        Payment previous = payment(), next = payment();
        Path snapshot = directory.resolve("payments.json"), log = directory.resolve("payments.jsonl");
        String legacy = GSON.toJson(List.of(Map.of("payment", previous, "result", Result.paid())));
        Files.writeString(snapshot, legacy);
        PaymentJournal journal = new PaymentJournal(directory);
        try {
            assertEquals(Status.PAID, result(journal.charge(previous, p -> fail("Legacy payment charged again"))).status());
            assertEquals(Status.PAID, result(journal.charge(next, p -> CompletableFuture.completedFuture(Result.paid()))).status());
            assertEquals(legacy, Files.readString(snapshot));
            assertEquals(2, Files.readAllLines(log).size());
            long length = Files.size(log);
            assertEquals(Status.PAID, result(journal.charge(next, p -> fail("Unexpected repeated charge"))).status());
            assertEquals(length, Files.size(log));
        } finally { stop(journal); }
        PaymentJournal restarted = new PaymentJournal(directory);
        try {
            for (Payment p : List.of(previous, next))
                assertEquals(Status.PAID, result(restarted.charge(p, q -> fail("Payment charged after restart"))).status());
        } finally { stop(restarted); }
    }
    @Test void failedLogWriteBeforeWithdrawalCannotCharge() throws Exception {
        PaymentJournal journal = new PaymentJournal(directory);
        try {
            Files.createDirectory(directory.resolve("payments.jsonl"));
            assertEquals(Status.REJECTED, result(journal.charge(payment(), p -> fail("Withdrawal without journal"))).status());
        } finally { stop(journal); }
    }
    @Test void receiptWriteFailureCanBeRetriedWithoutCallingTheEconomyAgain() throws Exception {
        Payment payer = payment();
        Path log = directory.resolve("payments.jsonl"), saved = directory.resolve("saved");
        PaymentJournal journal = new PaymentJournal(directory);
        try {
            CountDownLatch started = new CountDownLatch(1);
            CompletableFuture<Result> receipt = new CompletableFuture<>();
            var charge = journal.charge(payer, p -> {
                started.countDown();
                return receipt;
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            Files.move(log, saved);
            Files.createDirectory(log);
            receipt.complete(Result.paid());
            assertEquals(Status.UNKNOWN, result(charge).status());
            Files.delete(log);
            Files.move(saved, log);
            assertEquals(Status.PAID, result(journal.charge(payer, p -> fail("Already withdrawn"))).status());
        } finally { stop(journal); }
        PaymentJournal restarted = new PaymentJournal(directory);
        try {
            assertEquals(Status.PAID, result(restarted.charge(payer, p -> fail("Receipt not restored"))).status());
        } finally { stop(restarted); }
    }
    @Test void incompleteLogIsNotSilentlyDiscarded() throws Exception {
        Path log = directory.resolve("payments.jsonl");
        Files.writeString(log, "{\"payment\":");
        assertThrows(java.io.IOException.class, () -> new PaymentJournal(directory));
        assertEquals("{\"payment\":", Files.readString(log));
    }
    @Test void missingActiveLogIsNotRecreatedOverLostHistory() throws Exception {
        var journal = new PaymentJournal(directory);
        try {
            assertEquals(Status.PAID, result(journal.charge(payment(), p -> CompletableFuture.completedFuture(Result.paid()))).status());
            Path log = directory.resolve("payments.jsonl");
            Files.move(log, directory.resolve("saved"));
            assertEquals(Status.REJECTED, result(journal.charge(payment(), p -> fail("Missing history"))).status());
            assertTrue(Files.notExists(log));
        } finally { stop(journal); }
    }
    @Test void sparseJournalPrunesOldSettledRecordsButRetainsUncertainPayments() throws Exception {
        long then = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(31);
        Payment p = payment();
        Payment old = new Payment(p.id(), p.playerId(), p.playerName(), p.amount(), p.backend(), then);
        Payment review = new Payment(UUID.randomUUID().toString(), p.playerId(), p.playerName(), p.amount(), p.backend(), then);
        Path file = directory.resolve("payments.json");
        Files.writeString(file, GSON.toJson(List.of(Map.of("payment", old, "result", Result.paid()),
                Map.of("payment", review, "result", Result.unknown()))));
        var journal = new PaymentJournal(directory);
        try {
            assertEquals(Status.PAID, result(journal.charge(payment(), ignored -> CompletableFuture.completedFuture(Result.paid()))).status());
            assertFalse(Files.readString(file).contains(old.id()));
            assertTrue(Files.readString(file).contains(review.id()));
            assertEquals(Status.UNKNOWN, result(journal.charge(review, ignored -> fail())).status());
        } finally { stop(journal); }
    }
    @Test void compactionPreservesPendingAndPaidRecordsAcrossInterruptedRotation() throws Exception {
        Payment paid = payment(), pending = payment();
        Path log = directory.resolve("payments.jsonl");
        var entry = new LinkedHashMap<String, Object>();
        entry.put("payment", pending);
        entry.put("result", null);
        StringBuilder data = new StringBuilder(GSON.toJson(entry)).append('\n');
        for (int i = 1; i < 1024; i++)
            data.append(GSON.toJson(Map.of("payment", i == 1 ? paid : payment(), "result", Result.paid()))).append('\n');
        Files.writeString(log, data);
        PaymentJournal journal = new PaymentJournal(directory);
        try {
            assertEquals(Status.PAID, result(journal.charge(payment(), p -> CompletableFuture.completedFuture(Result.paid()))).status());
            assertTrue(Files.isRegularFile(directory.resolve("payments.json")));
            assertEquals(2, Files.readAllLines(log).size());
        } finally { stop(journal); }
        Files.writeString(log, data + Files.readString(log));
        PaymentJournal restarted = new PaymentJournal(directory);
        try {
            assertEquals(Status.PAID, result(restarted.charge(paid, p -> fail())).status());
            assertEquals(Status.UNKNOWN, result(restarted.charge(pending, p -> fail())).status());
        } finally { stop(restarted); }
    }
}
