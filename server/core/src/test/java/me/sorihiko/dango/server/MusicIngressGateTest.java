package me.sorihiko.dango.server;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class MusicIngressGateTest {
    @Test void limitsFrameAndByteWorkBeforeAssembly() {
        var gate = new MusicIngressGate();
        UUID player = UUID.randomUUID();
        for (int i = 0; i < 64; i++) assertTrue(gate.acceptFrame(player, 1));
        assertFalse(gate.acceptFrame(player, 1));
        gate.remove(player);

        UUID largeSender = UUID.randomUUID();
        assertTrue(gate.acceptFrame(largeSender, 2 * 1024 * 1024));
        assertFalse(gate.acceptFrame(largeSender, 1));
        assertFalse(gate.acceptFrame(UUID.randomUUID(), -1));
    }

    @Test void boundsQueuedMessagesAndInvalidProtocolNotices() {
        var gate = new MusicIngressGate();
        for (int i = 0; i < 512; i++) assertTrue(gate.reserveMessage());
        assertFalse(gate.reserveMessage());
        gate.releaseMessage();
        assertTrue(gate.reserveMessage());

        UUID player = UUID.randomUUID();
        assertTrue(gate.acceptFrame(player, 1));
        assertTrue(gate.shouldNotifyInvalid(player));
        assertFalse(gate.shouldNotifyInvalid(player));
        gate.remove(player);
        assertFalse(gate.shouldNotifyInvalid(player));
    }
}
