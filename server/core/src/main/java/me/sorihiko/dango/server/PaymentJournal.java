package me.sorihiko.dango.server;

import com.google.gson.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import static me.sorihiko.dango.protocol.MusicProtocol.GSON;
import static me.sorihiko.dango.server.EconomyService.*;

/** Vault and a local file cannot commit atomically. An interrupted withdrawal is kept for manual reconciliation. */
public final class PaymentJournal implements AutoCloseable {
    private static final int COMPACT_AFTER = 1024;
    private static final int MAX_RECORDS = 50000;
    private static final long RETENTION_MS = TimeUnit.DAYS.toMillis(30);
    private static final System.Logger LOGGER = System.getLogger(PaymentJournal.class.getName());
    private record Record(Payment payment, Result result) {}
    private final Path file, log;
    private long logBytes;
    private int logEntries;
    private long nextPrune;
    private final Map<String, Record> records = new LinkedHashMap<>();
    private final Map<String, Record> unsavedReceipts = new HashMap<>();
    private final Map<String, CompletableFuture<Result>> running = new HashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "MineKU-Payments"));
    private volatile boolean closed;
    private final CompletableFuture<Void> termination = new CompletableFuture<>();

    public PaymentJournal(Path directory) throws Exception {
        file = directory.resolve("payments.json");
        log = directory.resolve("payments.jsonl");
        if (!Files.notExists(file)) {
            for (JsonElement item : JsonParser.parseString(Files.readString(file)).getAsJsonArray())
                restore(GSON.fromJson(item, Record.class));
        }
        if (!Files.notExists(log)) {
            String data = Files.readString(log);
            if (!data.isEmpty() && !data.endsWith("\n")) throw new IOException("Incomplete payments.jsonl, check the last transaction before restarting");
            logBytes = Files.size(log);
            for (String line : data.lines().toList()) {
                try { restore(GSON.fromJson(line, Record.class)); }
                catch (RuntimeException e) { throw new IOException("Invalid payments.jsonl at line " + (logEntries + 1), e); }
                logEntries++;
            }
        }
    }
    private void restore(Record record) {
        EconomyWire.validatePayment(record.payment);
        if (record.result != null && (record.result.status() == null || record.result.message() == null))
            throw new IllegalArgumentException("Invalid payment receipt");
        Record previous = records.get(record.payment.id());
        if (previous != null) {
            if (!previous.payment.equals(record.payment)) throw new IllegalArgumentException("Conflicting transaction details");
            // After a crash during compaction the snapshot may already contain this entire log.
            if (settled(previous)) {
                if (settled(record) && previous.result.status() != record.result.status())
                    throw new IllegalArgumentException("Conflicting payment receipts");
                return;
            }
        }
        records.put(record.payment.id(), record);
    }
    private static boolean settled(Record record) {
        return record.result != null && (record.result.status() == Status.PAID || record.result.status() == Status.REJECTED);
    }
    public CompletionStage<Result> charge(Payment payment, Function<Payment, CompletionStage<Result>> withdraw) {
        CompletableFuture<Result> answer = new CompletableFuture<>();
        execute(() -> {
            Record previous = records.get(payment.id());
            if (previous != null) {
                if (!previous.payment.equals(payment)) {
                    answer.complete(Result.rejected("Transaction details do not match"));
                    return;
                }
                CompletableFuture<Result> active = running.get(payment.id());
                if (active != null) {
                    active.thenAccept(answer::complete);
                    return;
                }
                Record unsaved = unsavedReceipts.get(payment.id());
                if (unsaved != null) finish(unsaved, answer);
                else answer.complete(previous.result == null ? Result.unknown() : previous.result);
                return;
            }
            long now = System.currentTimeMillis();
            if (payment.createdAt() > now + 30000 || now - payment.createdAt() > 120000) {
                answer.complete(Result.rejected("The payment expired before it could be processed"));
                return;
            }
            try {
                if (logEntries >= COMPACT_AFTER || now >= nextPrune || records.size() >= MAX_RECORDS) compact(now);
                if (records.size() >= MAX_RECORDS) {
                    answer.complete(Result.rejected("The payment journal needs administrator maintenance"));
                    return;
                }
                append(new Record(payment, null));
            }
            catch (Exception e) {
                LOGGER.log(System.Logger.Level.WARNING, "Could not save payment intent " + payment.id(), e);
                answer.complete(Result.rejected("Could not save the payment record; no payment was made"));
                return;
            }
            running.put(payment.id(), answer);
            try {
                withdraw.apply(payment).whenComplete((result, failure) -> execute(() -> {
                    Result settled = failure == null && result != null && result.status() != Status.PENDING ? result : Result.unknown();
                    running.remove(payment.id());
                    finish(new Record(payment, settled), answer);
                }, answer));
            } catch (Exception e) {
                running.remove(payment.id());
                answer.complete(Result.unknown());
            }
        }, answer);
        return answer;
    }
    public CompletionStage<Result> reconcile(String id, boolean paid) {
        CompletableFuture<Result> answer = new CompletableFuture<>();
        execute(() -> {
            Record record = records.get(id);
            if (record == null || running.containsKey(id) || unsavedReceipts.containsKey(id) || settled(record)) {
                answer.complete(Result.rejected("Only an interrupted transaction can be reconciled"));
                return;
            }
            Result result = paid ? Result.paid() : Result.rejected("Payment cancelled after administrator review");
            try {
                append(new Record(record.payment, result));
                answer.complete(result);
            }
            catch (Exception e) {
                LOGGER.log(System.Logger.Level.WARNING, "Could not save payment reconciliation " + id, e);
                answer.complete(Result.unknown());
            }
        }, answer);
        return answer;
    }
    private void finish(Record record, CompletableFuture<Result> answer) {
        try {
            append(record);
            unsavedReceipts.remove(record.payment.id());
            answer.complete(record.result);
        } catch (IOException error) {
            // A later query retries the receipt write, never the Vault call.
            unsavedReceipts.put(record.payment.id(), record);
            LOGGER.log(System.Logger.Level.WARNING, "Could not save payment receipt " + record.payment.id(), error);
            answer.complete(Result.unknown());
        }
    }
    private void append(Record record) throws IOException {
        ByteBuffer data = StandardCharsets.UTF_8.encode(GSON.toJson(record) + "\n");
        int length = data.remaining();
        try (FileChannel channel = logBytes == 0
                ? FileChannel.open(log, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                : FileChannel.open(log, StandardOpenOption.WRITE)) {
            if (channel.size() != logBytes) throw new IOException("payments.jsonl changed on disk");
            channel.position(logBytes);
            try {
                while (data.hasRemaining()) channel.write(data);
                channel.force(true);
            } catch (IOException error) {
                channel.truncate(logBytes);
                channel.force(true);
                throw error;
            }
        }
        logBytes += length;
        logEntries++;
        records.put(record.payment.id(), record);
    }
    private void compact(long now) throws IOException {
        if (Files.notExists(log) ? logBytes != 0 : Files.size(log) != logBytes) throw new IOException("payments.jsonl changed on disk");
        List<Record> retained = records.values().stream()
                .filter(r -> !settled(r) || now - r.payment.createdAt() <= RETENTION_MS).toList();
        nextPrune = now + TimeUnit.DAYS.toMillis(1);
        if (logEntries < COMPACT_AFTER && retained.size() == records.size()) return;
        // Publish the complete checkpoint before resetting the log. Replaying either copy is idempotent.
        StateFiles.write(file, GSON.toJson(retained));
        StateFiles.write(log, "");
        logBytes = 0;
        logEntries = 0;
        records.clear();
        for (Record record : retained) records.put(record.payment.id(), record);
    }
    private void execute(Runnable task, CompletableFuture<Result> answer) {
        if (closed) {
            answer.complete(Result.pending());
            return;
        }
        try {
            worker.execute(task);
        } catch (RejectedExecutionException e) {
            answer.complete(Result.pending());
        }
    }
    public CompletionStage<Void> termination() { return termination; }
    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        worker.execute(() -> {
            running.values().forEach(f -> f.complete(Result.pending()));
            running.clear();
            termination.complete(null);
        });
        worker.shutdown();
    }
}
