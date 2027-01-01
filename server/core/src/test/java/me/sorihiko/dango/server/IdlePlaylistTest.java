package me.sorihiko.dango.server;

import me.sorihiko.dango.protocol.MusicProtocol.SongRef;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class IdlePlaylistTest {
    private static final long SECOND = 1_000_000_000L;
    private final ServerConfig config = new ServerConfig("server", "channel", 3, 100, 0, 2, false, BigDecimal.ZERO,
            "credits", false, "", List.of(new SongRef("netease", "1"), new SongRef("qq", "MID")), 30);
    private final IdlePlaylist idle = new IdlePlaylist();

    @Test void firstTrackWaitsThenContinuesInOrderWithOnlyOneWorker() {
        assertNull(idle.poll(config, 0));
        assertNull(idle.poll(config, 29 * SECOND));
        var first = idle.poll(config, 30 * SECOND);
        assertEquals("netease:1", first.song().key());
        assertNull(idle.poll(config, 31 * SECOND));
        assertTrue(idle.complete(first, config, 32 * SECOND, true));
        var next = idle.poll(config, 32 * SECOND);
        assertEquals("qq:MID", next.song().key());
        assertTrue(idle.complete(next, config, 33 * SECOND, true));
        assertEquals(first.song(), idle.poll(config, 33 * SECOND).song());
    }
    @Test void interruptedResolveIsDiscardedEvenAfterASecondIdlePeriod() {
        idle.poll(config, 0);
        var first = idle.poll(config, 30 * SECOND);
        idle.reset(true);
        assertNull(idle.poll(config, 31 * SECOND));
        assertNull(idle.poll(config, 61 * SECOND));
        assertFalse(idle.complete(first, config, 62 * SECOND, true));
        var retry = idle.poll(config, 62 * SECOND);
        assertEquals(first.song(), retry.song());
        assertFalse(idle.complete(first, config, 63 * SECOND, true));
        assertTrue(idle.complete(retry, config, 63 * SECOND, true));
    }
    @Test void failuresSkipUnavailableEntriesAndBackOffAfterOneFullPass() {
        idle.poll(config, 0);
        assertFalse(idle.complete(idle.poll(config, 30 * SECOND), config, 30 * SECOND, false));
        assertNull(idle.poll(config, 34 * SECOND));
        var second = idle.poll(config, 35 * SECOND);
        assertEquals("qq:MID", second.song().key());
        assertFalse(idle.complete(second, config, 35 * SECOND, false));
        assertNull(idle.poll(config, 94 * SECOND));
        assertEquals(2, idle.failures());
        assertTrue(idle.complete(idle.poll(config, 95 * SECOND), config, 95 * SECOND, true));
        assertEquals(0, idle.failures());
    }
}
