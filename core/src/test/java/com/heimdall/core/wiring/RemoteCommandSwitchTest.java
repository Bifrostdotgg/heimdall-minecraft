package com.heimdall.core.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.config.BootstrapConfig;
import com.heimdall.core.config.BootstrapStore;
import com.heimdall.core.config.ServerRole;
import com.heimdall.core.log.RecordingLogger;
import com.heimdall.core.testing.Await;
import com.heimdall.core.testing.FakePlatform;
import com.heimdall.stubbot.StubBot;
import com.heimdall.stubbot.StubBotConfig;
import java.nio.file.Path;
import java.util.Arrays;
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
}
