package me.sorihiko.dango.server;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.UUID;
import static me.sorihiko.dango.server.EconomyService.*;
import static org.junit.jupiter.api.Assertions.*;

class EconomyWireTest {
    private static final String SECRET = "synthetic-economy-wire-secret-long-enough";
    private final EconomyWire wire = new EconomyWire(SECRET);

    private Payment payment(String name, String backend) {
        return new Payment(UUID.randomUUID().toString(), UUID.randomUUID(), name,
                new BigDecimal("10.25"), backend, System.currentTimeMillis());
    }

    @Test void rejectsUnsafePlayerAndBackendNames() {
        byte[] player = wire.encode(new EconomyWire.Message("charge", payment("Player\nInjected", "lobby"), null));
        assertThrows(IllegalArgumentException.class, () -> wire.decode(player));

        byte[] backend = wire.encode(new EconomyWire.Message("charge", payment("Player", "lobby\r\nforged"), null));
        assertThrows(IllegalArgumentException.class, () -> wire.decode(backend));
    }

    @Test void rejectsBlankPaymentRoutingFields() {
        byte[] player = wire.encode(new EconomyWire.Message("charge", payment(" ", "lobby"), null));
        assertThrows(IllegalArgumentException.class, () -> wire.decode(player));

        byte[] backend = wire.encode(new EconomyWire.Message("charge", payment("Player", " "), null));
        assertThrows(IllegalArgumentException.class, () -> wire.decode(backend));
    }
}
