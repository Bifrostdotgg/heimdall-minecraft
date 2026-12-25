package com.heimdall.module.whitelist;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.config.ServerRole;
import com.heimdall.core.http.ApiSettings;
import com.heimdall.core.http.HeimdallApi;
import com.heimdall.core.json.Payload;
import com.heimdall.core.log.LogLevel;
import com.heimdall.core.mirror.MirrorStore;
import com.heimdall.core.pipeline.LoginAttempt;
import com.heimdall.core.pipeline.Verdict;
import com.heimdall.core.roles.RoleSyncSink;
import com.heimdall.stubbot.Outcome;
import com.heimdall.stubbot.PlayerFixture;
import com.heimdall.stubbot.StubBotConfig;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Logins during a bot outage that outlasts the mirror's ordinary window. */
class WhitelistOutageHoldTest {

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    /** A gate and its mirror on a clock the test moves, with the module's own rules. */
    private final class Gate {

        final WhitelistMirrorService mirror;
        final WhitelistLoginInterceptor interceptor;

        Gate(WhitelistHarness h, Path dir, Payload payload) {
            WhitelistSettings settings = new WhitelistSettings(payload);
            MirrorStore<String> store = MirrorStore
                    .builder(h.logger, dir.resolve("outage-mirror.json"), String.class)
                    .policy(WhitelistMirrorService.policy(settings)
                            .saveDebounceMs(0).clock(now::get).build())
                    .open();
            HeimdallApi api = new HeimdallApi(h.apiClient);
            mirror = new WhitelistMirrorService(h.logger, api, store, () -> settings);
            interceptor = new WhitelistLoginInterceptor(h.logger, ServerRole.STANDALONE,
                    () -> settings, mirror,
                    new ConnectionAttemptReporter(h.logger, api, h.platform, h.executors.io(),
                            () -> RoleSyncSink.NONE),
                    () -> Boolean.TRUE);
        }

        Verdict.Decision login(String uuid) {
            return interceptor.intercept(LoginAttempt.builder(UUID.fromString(uuid))
                    .username("Steve").ipAddress("203.0.113.7").build()).decision();
        }
    }

    private void advanceHours(long hours) {
        now.addAndGet(TimeUnit.HOURS.toMillis(hours));
    }

    @Test
    @DisplayName("a whitelisted player still gets in days into an outage, up to the limit")
    void whitelistedPlayersOutlastTheWindow(@TempDir Path dir) {
        try (WhitelistHarness h = WhitelistHarness.standalone(dir)) {
            Gate gate = new Gate(h, dir, Payload.empty());
            gate.mirror.syncNow();
            h.breakTheBot();

            advanceHours(2);
            gate.mirror.syncNow();
            gate.mirror.sweepExpired();
            assertEquals(Verdict.Decision.ALLOW, gate.login(WhitelistHarness.ALLOWED));
            assertEquals(Verdict.Decision.DENY, gate.login(WhitelistHarness.DENIED));

            advanceHours(5 * 24);
            assertEquals(Verdict.Decision.ALLOW, gate.login(WhitelistHarness.ALLOWED));
            assertEquals(Verdict.Decision.ALLOW,
                    new Gate(h, dir, Payload.empty()).login(WhitelistHarness.ALLOWED),
                    "a restart during the outage changes nothing");

            advanceHours(2 * 24);
            assertEquals(Verdict.Decision.DENY, gate.login(WhitelistHarness.ALLOWED));
        }
    }

    @Test
    @DisplayName("outageHoldHours sets the limit, and 0 keeps only the ordinary window")
    void theLimitIsASetting(@TempDir Path dir) {
        try (WhitelistHarness h = WhitelistHarness.standalone(dir)) {
            Gate gate = new Gate(h, dir, Payload.builder().put("outageHoldHours", 0).build());
            gate.mirror.syncNow();
            h.breakTheBot();

            advanceHours(2);

            assertEquals(Verdict.Decision.DENY, gate.login(WhitelistHarness.ALLOWED));
        }
    }

    @Test
    @DisplayName("a player the bot sends to link their account is not held afterwards")
    void aLinkCodeEndsTheHold(@TempDir Path dir) {
        try (WhitelistHarness h = WhitelistHarness.standalone(dir)) {
            Gate gate = new Gate(h, dir, Payload.empty());
            gate.mirror.syncNow();
            advanceHours(2);

            h.bot.fixtures().put(
                    PlayerFixture.of(WhitelistHarness.ALLOWED, "Steve", Outcome.PENDING_AUTH));
            assertEquals(Verdict.Decision.DENY, gate.login(WhitelistHarness.ALLOWED));

            h.breakTheBot();
            assertEquals(Verdict.Decision.DENY, gate.login(WhitelistHarness.ALLOWED));
        }
    }

    @Test
    @DisplayName("a refused token is an answer, not an outage: only the ordinary window applies")
    void aRefusedTokenDoesNotUseTheHold(@TempDir Path dir) {
        try (WhitelistHarness h = WhitelistHarness.standalone(dir)) {
            Gate gate = new Gate(h, dir, Payload.empty());
            gate.mirror.syncNow();
            h.apiClient.reconfigure(settings(h, StubBotConfig.DEFAULT_GUILD_ID, "not-the-token"));

            assertEquals(Verdict.Decision.ALLOW, gate.login(WhitelistHarness.ALLOWED));
            advanceHours(2);
            assertEquals(Verdict.Decision.DENY, gate.login(WhitelistHarness.ALLOWED));
        }
    }

    @Test
    @DisplayName("a 401 or 403 that is not the bot's own JSON is a proxy talking, so the hold applies")
    void aProxysRefusalUsesTheHold(@TempDir Path dir) throws Exception {
        for (int status : new int[] {401, 403}) {
            HttpServer proxy = HttpServer.create(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            byte[] page = "<html>blocked</html>".getBytes(StandardCharsets.UTF_8);
            proxy.createContext("/", exchange -> {
                exchange.sendResponseHeaders(status, page.length);
                exchange.getResponseBody().write(page);
                exchange.close();
            });
            proxy.start();
            try (WhitelistHarness h = WhitelistHarness.standalone(dir.resolve("s" + status))) {
                Gate gate = new Gate(h, dir.resolve("s" + status), Payload.empty());
                gate.mirror.syncNow();
                h.apiClient.reconfigure(ApiSettings.builder()
                        .baseUrl("http://127.0.0.1:" + proxy.getAddress().getPort())
                        .guildId(StubBotConfig.DEFAULT_GUILD_ID).apiKey(StubBotConfig.DEFAULT_API_KEY)
                        .serverId("survival").timeoutMs(4000).retries(1).retryDelayMs(20).build());

                advanceHours(2);
                assertEquals(Verdict.Decision.ALLOW, gate.login(WhitelistHarness.ALLOWED));
                assertTrue(h.logger.logged(LogLevel.WARN, "whitelist check failed"),
                        h.logger.records().toString());
            } finally {
                proxy.stop(0);
            }
        }
    }

    @Test
    @DisplayName("a server with no guild does not use the hold either")
    void noGuildDoesNotUseTheHold(@TempDir Path dir) {
        try (WhitelistHarness h = WhitelistHarness.standalone(dir)) {
            Gate gate = new Gate(h, dir, Payload.empty());
            gate.mirror.syncNow();
            h.apiClient.reconfigure(settings(h, "", StubBotConfig.DEFAULT_API_KEY));

            assertEquals(Verdict.Decision.ALLOW, gate.login(WhitelistHarness.ALLOWED));
            advanceHours(2);
            assertEquals(Verdict.Decision.DENY, gate.login(WhitelistHarness.ALLOWED));
        }
    }

    private static ApiSettings settings(WhitelistHarness h, String guildId, String apiKey) {
        return ApiSettings.builder().baseUrl(h.bot.baseUrl()).guildId(guildId).apiKey(apiKey)
                .serverId("survival").timeoutMs(4000).retries(1).retryDelayMs(20).build();
    }

    @Test
    @DisplayName("nothing is held once the sync poll is switched off")
    void noHoldWithoutThePoll(@TempDir Path dir) {
        try (WhitelistHarness h = WhitelistHarness.standalone(dir)) {
            new Gate(h, dir, Payload.empty()).mirror.syncNow();
            h.breakTheBot();
            Gate gate = new Gate(h, dir, Payload.builder().put("prewarmEnabled", false).build());
            UUID player = UUID.fromString(WhitelistHarness.ALLOWED);

            assertTrue(gate.mirror.isHeldForOutage(player), "the ordinary window still counts");
            advanceHours(2);
            assertFalse(gate.mirror.isHeldForOutage(player));
            assertEquals(Verdict.Decision.DENY, gate.login(WhitelistHarness.ALLOWED));
        }
    }

    @Test
    @DisplayName("outageHoldHours is limited to 0 to 720, and said once")
    void theLimitIsLimited(@TempDir Path dir) {
        assertEquals(720L, hold(100_000L));
        assertEquals(720L, hold(720L));
        assertEquals(0L, hold(-5L));
        assertEquals(168L, new WhitelistSettings(Payload.empty()).outageHoldHours());

        try (WhitelistHarness h = WhitelistHarness.standalone(dir)) {
            Payload far = Payload.builder().put("outageHoldHours", 100_000L).build();
            h.enableWith(far);
            h.enableWith(Payload.builder().put("outageHoldHours", 100_000L)
                    .put("extendOnJoin", 5).build());

            assertEquals(1, h.logger.at(LogLevel.WARN).stream()
                    .filter(line -> line.message.contains("outageHoldHours is 100000")).count());
        }
    }

    private static long hold(long hours) {
        return new WhitelistSettings(
                Payload.builder().put("outageHoldHours", hours).build()).outageHoldHours();
    }

    @Test
    @DisplayName("with the bot answering, its answer decides, and a refusal is remembered")
    void aRefusalEndsTheHold(@TempDir Path dir) {
        try (WhitelistHarness h = WhitelistHarness.standalone(dir)) {
            Gate gate = new Gate(h, dir, Payload.empty());
            gate.mirror.syncNow();
            UUID player = UUID.fromString(WhitelistHarness.ALLOWED);
            advanceHours(2);
            assertTrue(gate.mirror.isHeldForOutage(player));

            h.bot.fixtures().put(PlayerFixture.of(WhitelistHarness.ALLOWED, "Steve", Outcome.DENY));
            assertEquals(Verdict.Decision.DENY, gate.login(WhitelistHarness.ALLOWED));
            assertFalse(gate.mirror.isHeldForOutage(player));

            h.breakTheBot();
            assertEquals(Verdict.Decision.DENY, gate.login(WhitelistHarness.ALLOWED));
        }
    }
}
