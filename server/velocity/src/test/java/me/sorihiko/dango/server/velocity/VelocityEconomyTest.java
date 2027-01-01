package me.sorihiko.dango.server.velocity;

import com.google.gson.JsonParser;
import com.velocitypowered.api.proxy.*;
import com.velocitypowered.api.proxy.server.*;
import com.velocitypowered.api.scheduler.*;
import me.sorihiko.dango.server.EconomyWire;
import org.junit.jupiter.api.Test;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import static me.sorihiko.dango.server.EconomyService.*;
import static org.junit.jupiter.api.Assertions.*;

class VelocityEconomyTest {
    private static final String SECRET = "synthetic-velocity-test-secret-long-enough";
    private final Payment payment = new Payment(UUID.randomUUID().toString(), UUID.randomUUID(), "Player", BigDecimal.TEN, "lobby", System.currentTimeMillis());
    private final AtomicInteger sent = new AtomicInteger(), cancelled = new AtomicInteger();
    private Runnable timeout;

    private static <T> T stub(Class<T> type, BiFunction<String, Object[], Object> handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> switch (method.getName()) {
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> handler.apply(method.getName(), args);
        }));
    }
    private ServerConnection connection(String name) {
        return stub(ServerConnection.class, (method, args) -> new ServerInfo(name, new InetSocketAddress("127.0.0.1", 25565)));
    }
    private VelocityEconomy bridge() {
        ScheduledTask task = stub(ScheduledTask.class, (method, args) -> {
            cancelled.incrementAndGet();
            return null;
        });
        Scheduler scheduler = stub(Scheduler.class, (method, args) -> {
            timeout = (Runnable) args[1];
            return new Scheduler.TaskBuilder() {
                @Override public Scheduler.TaskBuilder delay(long time, java.util.concurrent.TimeUnit unit) { return this; }
                @Override public Scheduler.TaskBuilder repeat(long time, java.util.concurrent.TimeUnit unit) { throw new AssertionError(); }
                @Override public Scheduler.TaskBuilder clearDelay() { throw new AssertionError(); }
                @Override public Scheduler.TaskBuilder clearRepeat() { throw new AssertionError(); }
                @Override public ScheduledTask schedule() { return task; }
            };
        });
        RegisteredServer backend = stub(RegisteredServer.class, (method, args) -> {
            sent.incrementAndGet();
            return true;
        });
        ProxyServer proxy = stub(ProxyServer.class, (method, args) -> switch (method) {
            case "getScheduler" -> scheduler;
            case "getServer" -> Optional.of(backend);
            default -> throw new AssertionError(method);
        });
        return new VelocityEconomy(proxy, this, SECRET);
    }
    @Test void generatedDescriptorUsesProjectVersion() throws Exception {
        try (var stream = getClass().getResourceAsStream("/velocity-plugin.json")) {
            var metadata = JsonParser.parseReader(new InputStreamReader(Objects.requireNonNull(stream), StandardCharsets.UTF_8)).getAsJsonObject();
            assertEquals(System.getProperty("minekumusic.version"), metadata.get("version").getAsString());
            assertEquals("minekumusic", metadata.get("id").getAsString());
        }
    }
    @Test void matchedReceiptSettlesOnlyOnceOnTheOriginalBackend() {
        try (var bridge = bridge()) {
            var first = bridge.charge(payment).toCompletableFuture();
            assertSame(first, bridge.charge(payment));
            byte[] receipt = new EconomyWire(SECRET).encode(new EconomyWire.Message("receipt", payment, Result.paid()));
            bridge.receive(connection("other"), receipt);
            assertFalse(first.isDone());
            bridge.receive(connection("lobby"), receipt);
            assertEquals(Status.PAID, first.getNow(null).status());
            assertEquals(1, sent.get());
            assertEquals(1, cancelled.get());
        }
    }
    @Test void timeoutAndShutdownLeaveTheOriginalTransactionPending() {
        var bridge = bridge();
        var first = bridge.charge(payment).toCompletableFuture();
        timeout.run();
        assertEquals(Status.PENDING, first.getNow(null).status());
        var retry = bridge.charge(payment).toCompletableFuture();
        bridge.close();
        assertEquals(Status.PENDING, retry.getNow(null).status());
        assertEquals(2, cancelled.get());
    }
}
