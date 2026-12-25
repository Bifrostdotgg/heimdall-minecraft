package com.heimdall.module.whitelist;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.config.ServerRole;
import com.heimdall.core.http.HeimdallApi;
import com.heimdall.core.json.Payload;
import com.heimdall.core.mirror.MirrorStore;
import com.heimdall.core.pipeline.LoginAttempt;
import com.heimdall.core.pipeline.Verdict;
import com.heimdall.core.roles.RoleSyncSink;
import com.heimdall.stubbot.Outcome;
import com.heimdall.stubbot.PlayerFixture;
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
