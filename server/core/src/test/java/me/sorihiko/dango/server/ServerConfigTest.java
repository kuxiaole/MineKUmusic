package me.sorihiko.dango.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.math.BigDecimal;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;

class ServerConfigTest {
    @TempDir Path plugins;

    @Test void idlePlaylistDefaultsOffAndChecksBothSourcesOnReload() throws Exception {
        var original = ServerConfig.load(plugins);
        assertTrue(original.idlePlaylist().isEmpty()); assertEquals(30, original.idleDelaySeconds());
        Path file = plugins.resolve("config.properties");
        String header = "server-id=" + original.serverId() + "\n";
        Files.writeString(file, header + "idle-delay-seconds=0\nidle-playlist=netease:42, qq:AbC01\n");
        var loaded = ServerConfig.load(plugins, original);
        assertEquals("netease:42", loaded.idlePlaylist().getFirst().key());
        assertEquals("qq:AbC01", loaded.idlePlaylist().getLast().key());
        assertEquals(0, loaded.idleDelaySeconds()); assertEquals(loaded, ServerConfig.load(plugins));
        for (String setting : new String[]{"idle-delay-seconds=-1", "idle-delay-seconds=3601", "idle-playlist=qq:bad MID",
                "idle-playlist=netease:0", "idle-playlist=netease:01", "idle-playlist=other:2", "idle-playlist=qq:a,",
                "idle-playlist=" + "qq:a,".repeat(100) + "qq:b"}) {
            Files.writeString(file, header + setting);
            assertThrows(IllegalArgumentException.class, () -> ServerConfig.load(plugins, loaded), setting);
            assertEquals(header + setting, Files.readString(file));
        }
    }

    @Test void fabricPlatformIgnoresPaidBridgeSettingsAndReadsAdminOpLevel() throws Exception {
        Path file = plugins.resolve("config.properties");
        Files.writeString(file, "request-fee-enabled=true\nrequest-fee-amount=2.5\ncurrency-name=Fixture credits\neconomy-bridge-only=true\neconomy-bridge-secret=synthetic-configuration-secret\n");
        ServerConfig first = ServerConfig.load(plugins, null, false);
        assertFalse(first.requestFeeEnabled()); assertEquals(BigDecimal.ZERO, first.requestPrice());
        assertFalse(first.economyBridgeOnly()); assertEquals("", first.economyBridgeSecret());
        assertTrue(Files.exists(plugins.resolve("netease-cookie.json")));
        assertTrue(Files.exists(plugins.resolve("qq-cookie.json")));
        assertEquals(2, first.adminOpLevel());
        Files.writeString(file, "server-id=" + first.serverId() + "\nrequest-fee-enabled=true\nrequest-fee-amount=2.5\ncurrency-name=Fixture credits\neconomy-bridge-only=true\neconomy-bridge-secret=synthetic-other-secret\nadmin-op-level=4\n");
        ServerConfig reloaded = ServerConfig.load(plugins, first, false);
        assertFalse(reloaded.requestFeeEnabled()); assertFalse(reloaded.economyBridgeOnly());
        assertEquals("", reloaded.economyBridgeSecret()); assertEquals(4, reloaded.adminOpLevel());
        assertEquals(first.serverId(), reloaded.serverId());
        Files.writeString(file, "server-id=" + first.serverId() + "\nadmin-op-level=5\n");
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.load(plugins, first, false));
        Files.writeString(file, "server-id=" + first.serverId() + "\nadmin-op-level=0\n");
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.load(plugins, first, false));
    }

    @Test void chargingDefaultsToDisabledWithKuCurrency() throws Exception {
        ServerConfig config = ServerConfig.load(plugins);
        assertFalse(config.requestFeeEnabled()); assertEquals(BigDecimal.ZERO, config.requestPrice());
        assertEquals("KU\u5e01", config.currencyName()); assertFalse(config.economyBridgeOnly());
    }
    @Test void priceCurrencyAndBackendModeCanBeConfigured() throws Exception {
        Files.writeString(plugins.resolve("config.properties"), "request-fee-enabled=true\nrequest-fee-amount=2.50\ncurrency-name=Fixture credits\neconomy-bridge-only=true\neconomy-bridge-secret=synthetic-configuration-secret-for-tests\n");
        ServerConfig config = ServerConfig.load(plugins);
        assertEquals(new BigDecimal("2.5"), config.requestPrice()); assertEquals("Fixture credits", config.currencyName());
        assertTrue(config.economyBridgeOnly());
    }
    @Test void priceRequiresNonNegativeAmountsWithAtMostTwoDecimalPlaces() throws Exception {
        for (String amount : new String[]{"-1", "0.001", "1000001"}) {
            Files.writeString(plugins.resolve("config.properties"), "request-fee-amount=" + amount + "\n");
            assertThrows(IllegalArgumentException.class, () -> ServerConfig.load(plugins));
        }
    }

    @Test void chineseCommentsAndExistingValuesSurviveUpgradeAndRestart() throws Exception {
        Path file = plugins.resolve("config.properties");
        Properties original = new Properties();
        original.setProperty("server-id", "synthetic-comment-upgrade");
        original.setProperty("channel-name", " 合成频道:=测试\\名称");
        original.setProperty("request-fee-enabled", "true");
        original.setProperty("request-fee-amount", "2.50");
        original.setProperty("currency-name", "测试KU币");
        original.setProperty("economy-bridge-secret", "synthetic-test-secret-only:=not-a-real-credential\\");
        original.setProperty("custom:option", " 合成值\n保留特殊字符:=\\");
        try (var writer = Files.newBufferedWriter(file)) { original.store(writer, null); }
        ServerConfig first = ServerConfig.load(plugins);
        String annotated = Files.readString(file);
        assertEquals(first, ServerConfig.load(plugins));
        assertEquals(annotated, Files.readString(file));
        Properties reloaded = new Properties();
        try (var reader = Files.newBufferedReader(file)) { reloaded.load(reader); }
        for (String key : original.stringPropertyNames()) assertEquals(original.getProperty(key), reloaded.getProperty(key), key);
        int documented = 0;
        String previous = "";
        for (String line : annotated.lines().toList()) {
            if (!line.isBlank() && !line.startsWith("#")) {
                assertTrue(previous.startsWith("#") && previous.codePoints().anyMatch(c -> c >= 0x4e00 && c <= 0x9fff), line);
                documented++;
            }
            previous = line;
        }
        assertEquals(reloaded.size(), documented);
        assertTrue(annotated.contains("默认 KU币"));
        assertTrue(annotated.contains("单位：秒"));
    }

    @Test void freshInstallationUsesTheNewDirectoryAndBrand() throws Exception {
        Path preferred = plugins.resolve("MineKUmusic");
        assertEquals(preferred, ServerConfig.dataDirectory(preferred, "minekumusic", "DangoMusic"));
        assertEquals("MineKU Music", ServerConfig.load(preferred).channelName());
    }
    @Test void topologyChangesRequireRestartAndFailedReloadDoesNotRewriteTheFile() throws Exception {
        ServerConfig running = ServerConfig.load(plugins);
        Path file = plugins.resolve("config.properties");
        for (String setting : new String[]{"server-id=synthetic-other-channel", "economy-bridge-only=true",
                "economy-bridge-secret=synthetic-replacement-secret-not-a-real-credential"}) {
            String edited = "server-id=" + running.serverId() + "\n" + setting + "\n";
            Files.writeString(file, edited);
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ServerConfig.load(plugins, running));
            assertTrue(error.getMessage().contains("完整重启"));
            assertEquals(edited, Files.readString(file));
        }
    }

    @Test void existingFoliaAndVelocityConfigsKeepTheirServerIdAndFiles() throws Exception {
        for (String legacyName : new String[]{"DangoMusic", "dangomusic-server"}) {
            Path preferred = plugins.resolve("MineKUmusic");
            Path legacy = Files.createDirectories(plugins.resolve(legacyName));
            Files.writeString(legacy.resolve("config.properties"), "server-id=synthetic-network\nchannel-name=Existing channel\n");
            Files.writeString(legacy.resolve("queue.json"), "{\"queue\":[]}");
            Path selected = ServerConfig.dataDirectory(preferred, legacyName);
            assertEquals(legacy, selected);
            ServerConfig loaded = ServerConfig.load(selected);
            assertEquals("synthetic-network", loaded.serverId());
            assertEquals("Existing channel", loaded.channelName());
            assertEquals("{\"queue\":[]}", Files.readString(selected.resolve("queue.json")));
            assertFalse(Files.exists(preferred));
        }
    }

    @Test void lowercaseBrandDirectoryKeepsItsDataBeforeTheOriginalDirectory() throws Exception {
        Path preferred = plugins.resolve("MineKUmusic");
        Path lowercase = Files.createDirectories(plugins.resolve("minekumusic"));
        Path original = Files.createDirectories(plugins.resolve("DangoMusic"));
        Files.writeString(lowercase.resolve("config.properties"), "server-id=synthetic-lowercase\nchannel-name=Existing channel\n");
        Files.writeString(lowercase.resolve("queue.json"), "{\"queue\":[]}");
        Files.writeString(original.resolve("config.properties"), "server-id=synthetic-original\n");
        Path selected = ServerConfig.dataDirectory(preferred, "minekumusic", "DangoMusic");
        assertTrue(Files.isSameFile(lowercase, selected));
        ServerConfig loaded = ServerConfig.load(selected);
        assertEquals("synthetic-lowercase", loaded.serverId());
        assertEquals("Existing channel", loaded.channelName());
        assertEquals("{\"queue\":[]}", Files.readString(selected.resolve("queue.json")));
        assertEquals("server-id=synthetic-original\n", Files.readString(original.resolve("config.properties")));
    }

    @Test void batchRequestOptionsDefaultAndValidate() throws Exception {
        ServerConfig defaults = ServerConfig.load(plugins);
        assertTrue(defaults.batchRequestEnabled());
        assertFalse(defaults.batchRequestAdminOnly());
        assertEquals(10, defaults.batchRequestLimit());
        Path file = plugins.resolve("config.properties");
        String header = "server-id=" + defaults.serverId() + "\n";
        Files.writeString(file, header + "batch-request-enabled=false\nbatch-request-admin-only=true\nbatch-request-limit=25\n");
        ServerConfig custom = ServerConfig.load(plugins, defaults);
        assertFalse(custom.batchRequestEnabled());
        assertTrue(custom.batchRequestAdminOnly());
        assertEquals(25, custom.batchRequestLimit());
        for (String setting : new String[]{"batch-request-limit=0", "batch-request-limit=101", "batch-request-enabled=yes", "batch-request-admin-only=1"}) {
            Files.writeString(file, header + setting + "\n");
            assertThrows(IllegalArgumentException.class, () -> ServerConfig.load(plugins, custom), setting);
        }
        Files.writeString(file, header + "batch-request-limit=100\n");
        assertEquals(100, ServerConfig.load(plugins, custom).batchRequestLimit());
        Files.writeString(file, header + "batch-request-limit=-1\n");
        assertEquals(-1, ServerConfig.load(plugins, custom).batchRequestLimit());
    }

    @Test void minusOneDisablesQueueAndPlayerLimits() throws Exception {
        Path file = plugins.resolve("config.properties");
        String header = "server-id=synthetic-unlimited\n";
        Files.writeString(file, header + "player-queue-limit=-1\nqueue-limit=-1\nbatch-request-limit=-1\n");
        ServerConfig config = ServerConfig.load(plugins);
        assertEquals(-1, config.playerLimit());
        assertEquals(-1, config.queueLimit());
        assertEquals(-1, config.batchRequestLimit());
        for (String setting : new String[]{"player-queue-limit=0", "player-queue-limit=101",
                "queue-limit=0", "queue-limit=1001"}) {
            Files.writeString(file, header + setting + "\n");
            assertThrows(IllegalArgumentException.class, () -> ServerConfig.load(plugins), setting);
        }
    }

    @Test void explicitNewConfigTakesPrecedenceWithoutChangingLegacyFiles() throws Exception {
        Path preferred = Files.createDirectories(plugins.resolve("MineKUmusic"));
        Path legacy = Files.createDirectories(plugins.resolve("DangoMusic"));
        Files.writeString(preferred.resolve("config.properties"), "server-id=synthetic-new\n");
        Files.writeString(legacy.resolve("config.properties"), "server-id=synthetic-old\n");
        assertEquals(preferred, ServerConfig.dataDirectory(preferred, "minekumusic", "DangoMusic"));
        assertEquals("synthetic-new", ServerConfig.load(preferred).serverId());
        assertEquals("server-id=synthetic-old\n", Files.readString(legacy.resolve("config.properties")));
    }
}
