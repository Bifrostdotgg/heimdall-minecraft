package com.heimdall.core.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.config.BootstrapConfig;
import com.heimdall.core.config.BootstrapNotLoadedException;
import com.heimdall.core.config.BootstrapStore;
import com.heimdall.core.config.BootstrapUnreadableException;
import com.heimdall.core.config.ServerRole;
import com.heimdall.core.log.LogLevel;
import com.heimdall.core.log.RecordingLogger;
import com.heimdall.core.testing.Await;
import com.heimdall.core.testing.FakePlatform;
import com.heimdall.stubbot.StubBot;
import com.heimdall.stubbot.StubBotConfig;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The server owner's two switches over console commands, against a running tunnel. */
class RemoteCommandSwitchTest {

    private static final String SERVER_ID = "survival";

    private final RecordingLogger logger = new RecordingLogger(true);

    private static String send(StubBot bot, String command) throws Exception {
        return bot.ws().runCommand(StubBotConfig.DEFAULT_GUILD_ID, SERVER_ID, command, 5_000L)
                .get(10, TimeUnit.SECONDS).get("output").getAsString();
    }

    @Test
    @DisplayName("/hd disable console and remoteCommands: false each refuse, with an answer")
    void bothSwitchesRefuse(@TempDir Path dataDir) throws Exception {
        try (StubBot bot = StubBot.start(
                StubBotConfig.withDemoFixtures().bindHost("127.0.0.1").port(0))) {
            BootstrapStore store = new BootstrapStore(logger, dataDir.resolve("bootstrap.yml"));
            store.save(BootstrapConfig.builder()
                    .endpoint(bot.baseUrl())
                    .token(StubBotConfig.DEFAULT_API_KEY)
                    .serverId(SERVER_ID)
                    .build());
            FakePlatform platform = new FakePlatform(ServerRole.STANDALONE, dataDir);
            HeimdallRuntime runtime =
                    HeimdallRuntime.builder(logger, platform).bootstrapStore(store).build();
            try {
                runtime.start();
                assertNotNull(bot.ws().awaitConnection(
                        StubBotConfig.DEFAULT_GUILD_ID, SERVER_ID, 20_000L));
                Await.until("the tunnel", () -> runtime.tunnel().isConnected());

                assertEquals("dispatched: say one", send(bot, "say one"));

                runtime.setModuleLocallyDisabled("console", true);
                String disabled = send(bot, "say two");
                assertTrue(disabled.startsWith("remote commands are disabled on this server"), disabled);

                runtime.setModuleLocallyDisabled("console", false);
                assertEquals("dispatched: say three", send(bot, "say three"));

                runtime.persist(runtime.bootstrap().toBuilder().remoteCommands(false).build());
                String off = send(bot, "say four");
                assertTrue(off.contains("remoteCommands is off in bootstrap.yml"), off);

                assertEquals(Arrays.asList("say one", "say three"), platform.dispatchedCommands());
            } finally {
                runtime.close();
            }
        }
    }

    private HeimdallRuntime offline(Path dataDir) {
        return HeimdallRuntime.builder(logger, new FakePlatform(ServerRole.STANDALONE, dataDir))
                .bootstrapStore(new BootstrapStore(logger, dataDir.resolve("bootstrap.yml")))
                .build();
    }

    private static void write(Path dataDir, String text) throws Exception {
        Files.write(dataDir.resolve("bootstrap.yml"), text.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path dataDir) throws Exception {
        return new String(
                Files.readAllBytes(dataDir.resolve("bootstrap.yml")), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a reload that cannot read the file keeps the running config, switches included")
    void failedReloadKeepsTheRunningConfig(@TempDir Path dataDir) throws Exception {
        write(dataDir, "serverId: survival\nremoteCommands: false\ndisabledModules: console bridge\n");
        try (HeimdallRuntime runtime = offline(dataDir)) {
            runtime.start();
            BootstrapConfig before = runtime.bootstrap();

            for (String broken : new String[] {
                    "", "serverId: survival\nremoteCommands:false\n", "endpoint: [unclosed\n"}) {
                write(dataDir, broken);
                BootstrapUnreadableException refused =
                        assertThrows(BootstrapUnreadableException.class, runtime::reload, broken);
                assertTrue(refused.getMessage().contains("bootstrap.yml"), refused.getMessage());
                assertEquals(before, runtime.bootstrap(), broken);
                assertEquals(new HashSet<String>(Arrays.asList("console", "bridge")),
                        runtime.locallyDisabledModules());
                assertEquals("remoteCommands is off in bootstrap.yml", runtime.remoteCommandRefusal());
            }

            write(dataDir, "serverId: survival\nremoteCommands: true\n");
            runtime.reload();
            assertNull(runtime.remoteCommandRefusal(), "the owner's own edit and reload turn it on");
        }
    }

    @Test
    @DisplayName("a save made before the reload adopts the owner's edit instead of undoing it")
    void saveAdoptsTheOwnersEdit(@TempDir Path dataDir) throws Exception {
        write(dataDir, "serverId: survival\nremoteCommands: true\n");
        try (HeimdallRuntime runtime = offline(dataDir)) {
            runtime.start();
            assertNull(runtime.remoteCommandRefusal());

            write(dataDir, "remoteCommands: false\n" + read(dataDir));
            runtime.adoptGuild("111111111111111111");
            assertEquals("remoteCommands is off in bootstrap.yml", runtime.remoteCommandRefusal());
            assertTrue(read(dataDir).contains("remoteCommands: false"), read(dataDir));
            assertFalse(read(dataDir).contains("remoteCommands: true"), read(dataDir));
            assertEquals("111111111111111111", runtime.bootstrap().guildId());
        }
        try (HeimdallRuntime restarted = offline(dataDir)) {
            assertFalse(restarted.bootstrap().remoteCommands());
        }
    }

    @Test
    @DisplayName("a hand-added console entry survives a save, and only enabling console removes it")
    void saveAdoptsADisabledConsole(@TempDir Path dataDir) throws Exception {
        write(dataDir, "serverId: survival\n");
        try (HeimdallRuntime runtime = offline(dataDir)) {
            runtime.start();
            write(dataDir, "serverId: survival\ndisabledModules: console\n");
            runtime.persist(runtime.bootstrap().toBuilder().debug(true).build());
            assertNotNull(runtime.remoteCommandRefusal());

            runtime.setModuleLocallyDisabled("bridge", true);
            runtime.setModuleLocallyDisabled("bridge", false);
            assertNotNull(runtime.remoteCommandRefusal());

            runtime.setModuleLocallyDisabled("console", false);
            assertNull(runtime.remoteCommandRefusal());
        }
    }

    @Test
    @DisplayName("enabling another module never drops a console entry the running config has not seen")
    void enablingAnotherModuleKeepsConsoleOff(@TempDir Path dataDir) throws Exception {
        write(dataDir, "serverId: survival\ndisabledModules: bridge\n");
        try (HeimdallRuntime runtime = offline(dataDir)) {
            runtime.start();
            assertNull(runtime.remoteCommandRefusal());

            write(dataDir, "serverId: survival\ndisabledModules: bridge console\n");
            assertEquals(Collections.singleton("console"),
                    runtime.setModuleLocallyDisabled("bridge", false));
            assertNotNull(runtime.remoteCommandRefusal());
            assertTrue(read(dataDir).contains("disabledModules: console"), read(dataDir));
        }
    }

    @Test
    @DisplayName("a boot on an unreadable file refuses commands, and setup does not turn them on")
    void bootOnAnUnreadableFile(@TempDir Path dataDir) throws Exception {
        write(dataDir, "endpoint: [unclosed\nremoteCommands: false\n");
        try (HeimdallRuntime runtime = offline(dataDir)) {
            runtime.start();
            assertNotNull(runtime.remoteCommandRefusal());
            assertEquals(1, logger.at(LogLevel.SEVERE).size());

            runtime.applySetup(runtime.bootstrap().toBuilder()
                    .endpoint("http://127.0.0.1:9").token("shhh").serverId("survival").build());
            assertNotNull(runtime.remoteCommandRefusal());
            assertTrue(read(dataDir).contains("remoteCommands: false"), read(dataDir));
        }
        try (HeimdallRuntime restarted = offline(dataDir)) {
            assertEquals("remoteCommands is off in bootstrap.yml", restarted.remoteCommandRefusal());
        }
    }

    @Test
    @DisplayName("a server started on a broken file saves nothing over it until a reload reads it")
    void brokenFileIsNotOverwritten(@TempDir Path dataDir) throws Exception {
        String broken = "endpoint: http://127.0.0.1:9\ndebug true\ntoken: shhh\nserverId: survival\n";
        write(dataDir, broken);
        try (HeimdallRuntime runtime = offline(dataDir)) {
            runtime.start();

            String refused = assertThrows(BootstrapNotLoadedException.class,
                    () -> runtime.setModuleLocallyDisabled("bridge", true)).getMessage();
            assertTrue(refused.contains("line 2"), refused);
            assertTrue(refused.contains("/hd reload"), refused);
            assertThrows(BootstrapNotLoadedException.class,
                    () -> runtime.setModuleLocallyDisabled("console", false));
            assertThrows(BootstrapNotLoadedException.class, () -> runtime.persist(
                    runtime.bootstrap().toBuilder().updatesAuto("empty").build()));
            assertThrows(BootstrapNotLoadedException.class, runtime::adoptInstanceIdentity);
            runtime.adoptGuild("111111111111111111");
            assertEquals(broken, read(dataDir));
            assertFalse(runtime.locallyDisabledModules().contains("bridge"));

            // Fixed but not reloaded: what is running still knows nothing of the file.
            write(dataDir, broken.replace("debug true", "debug: true"));
            assertThrows(BootstrapNotLoadedException.class,
                    () -> runtime.setModuleLocallyDisabled("bridge", true));

            runtime.reload();
            runtime.setModuleLocallyDisabled("bridge", true);
            assertEquals("shhh", new BootstrapStore(logger, dataDir.resolve("bootstrap.yml"))
                    .read().token());
        }
        assertFalse(Files.exists(dataDir.resolve("bootstrap.yml.broken")));
    }

    @Test
    @DisplayName("setup replaces a broken file, keeps a copy of it, and saves work again after it")
    void setupKeepsTheBrokenFile(@TempDir Path dataDir) throws Exception {
        String broken = "debug true\ntoken: old\n";
        write(dataDir, broken);
        try (HeimdallRuntime runtime = offline(dataDir)) {
            runtime.start();
            runtime.applySetup(runtime.bootstrap().toBuilder()
                    .endpoint("http://127.0.0.1:9").token("new").serverId("survival").build());

            runtime.setModuleLocallyDisabled("bridge", true);
            assertEquals("new", runtime.bootstrap().token());
        }
        assertEquals(broken, new String(Files.readAllBytes(
                dataDir.resolve("bootstrap.yml.broken")), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("a clean file keeps what it says across a save, a reload and a restart")
    void cleanFilesAreStable(@TempDir Path dataDir) throws Exception {
        for (boolean on : new boolean[] {true, false}) {
            write(dataDir, "serverId: survival\nremoteCommands: " + on + "\n");
            try (HeimdallRuntime runtime = offline(dataDir)) {
                runtime.start();
                assertEquals(on, runtime.remoteCommandRefusal() == null);
                runtime.persist(runtime.bootstrap().toBuilder().debug(true).build());
                assertEquals(on, runtime.remoteCommandRefusal() == null);
                runtime.reload();
                assertEquals(on, runtime.remoteCommandRefusal() == null);
            }
            try (HeimdallRuntime restarted = offline(dataDir)) {
                assertEquals(on, restarted.remoteCommandRefusal() == null);
            }
        }
    }
}
