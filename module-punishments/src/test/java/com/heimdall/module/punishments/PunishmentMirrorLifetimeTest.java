package com.heimdall.module.punishments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.config.ServerRole;
import com.heimdall.core.json.Payload;
import com.heimdall.core.punish.PunishmentIp;
import com.heimdall.core.punish.PunishmentPermissions;
import com.heimdall.core.testing.FakeCommandSource;
import com.heimdall.core.testing.FakePlayer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * How long a server keeps enforcing a punishment it learned from the bot, and what a revoke does
 * when the mirror has nothing.
 *
 * <p>The production failure: a proxy that never restarts held its punishment mirror on a 24 hour
 * timer, and every five-minute poll after the last change to the ban list answered 304, which
 * renewed nothing. A day later the IP-banned player walked through the proxy and the limbo server,
 * and only the backend, which restarts twice a day, still refused them.
 *
 * <p><strong>No test here issues or applies a ban.</strong> In production a ban arriving from the
 * bot re-arms the mirror, so a test that issued one partway through would hide exactly the bug
 * this file is for. Every row reaches the mirror the way the proxy's did: through the sync.
 */
class PunishmentMirrorLifetimeTest {

    @TempDir
    Path dataDir;

    private static final String SALT = "replace-salt";
    /** Documentation range (RFC 5737), so no real address appears in a test. */
    private static final String BANNED_IP = "203.0.113.7";

    private static final UUID BANNED = UUID.fromString("0f0f0f0f-1111-2222-3333-444444444444");
    private static final String BANNED_NAME = "V0idReaper_";
    private static final UUID ALT = UUID.fromString("a1a1a1a1-5555-6666-7777-888888888888");
    private static final String ALT_NAME = "GHGuus";

    private static final String BOT_ID = "507f1f77bcf86cd799439011";

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private final LongSupplier clock = new LongSupplier() {
        @Override
        public long getAsLong() {
            return now.get();
        }
    };

    private static String ipBanSnapshot() {
        String digest = PunishmentIp.hash(BANNED_IP, SALT);
        return "{\"success\":true,\"data\":{\"punishments\":[{\"id\":\"" + BOT_ID + "\","
                + "\"type\":\"ipban\",\"targetUuid\":\"" + BANNED + "\","
                + "\"targetName\":\"" + BANNED_NAME + "\",\"ipDigest\":\"" + digest + "\","
                + "\"reason\":\"alting\"}],\"hash\":\"\\\"etag-ban\\\"\"}}";
    }

    private PunishmentsHarness gatekeeper(ScriptedPunishApi bot, String dir) {
        PunishmentsHarness harness = PunishmentsHarness.withApi(
                dataDir.resolve(dir), ServerRole.GATEKEEPER, bot.baseUrl());
        harness.module.clockForTest(clock);
        harness.enableReplace(SALT);
        return harness;
    }

    @Test
    @DisplayName("a gatekeeper still refuses an IP-banned login after 25 hours of unchanged polls")
    void ipBanOutlivesADayOf304s() throws Exception {
        try (ScriptedPunishApi bot = new ScriptedPunishApi()) {
            bot.syncResponds(ipBanSnapshot(), "\"etag-ban\"");
            PunishmentsHarness harness = gatekeeper(bot, "gate");
            try {
                waitFor(() -> "\"etag-ban\"".equals(harness.module.mirrorForTest().lastEtag()));
                assertTrue(harness.login(ALT, ALT_NAME, BANNED_IP).isDeny(), "refused on day one");

                // One poll an hour for 25 hours, each answered 304 because nothing changed.
                for (int hour = 0; hour < 25; hour++) {
                    now.addAndGet(TimeUnit.HOURS.toMillis(1));
                    int before = bot.countSuffix("/punishments/sync");
                    harness.module.sync(true);
                    waitFor(() -> bot.countSuffix("/punishments/sync") > before);
                }
                // The last poll's answer is applied on the HTTP thread after the request is seen.
                Thread.sleep(200L);

                List<ScriptedPunishApi.Hit> syncs = syncHits(bot);
                for (int i = 1; i < syncs.size(); i++) {
                    assertEquals("\"etag-ban\"", syncs.get(i).ifNoneMatch,
                            "every poll after the first was a conditional one the bot answered 304");
                }
                assertTrue(harness.login(ALT, ALT_NAME, BANNED_IP).isDeny(),
                        "25 hours on, with no change to the ban list, the address is still banned");
                assertTrue(harness.login(BANNED, BANNED_NAME, BANNED_IP).isDeny());
            } finally {
                harness.close();
            }
        }
    }

    @Test
    @DisplayName("a 304 to the held tag re-verifies every synced row")
    void a304Renews() throws Exception {
        try (ScriptedPunishApi bot = new ScriptedPunishApi()) {
            bot.syncResponds(ipBanSnapshot(), "\"etag-ban\"");
            PunishmentsHarness harness = gatekeeper(bot, "renew");
            try {
                waitFor(() -> "\"etag-ban\"".equals(harness.module.mirrorForTest().lastEtag()));
                String key = "ipban:" + PunishmentIp.hash(BANNED_IP, SALT);
                long first = harness.module.mirrorForTest().lastVerified(key);
                assertEquals(now.get(), first);

                now.addAndGet(TimeUnit.HOURS.toMillis(3));
                harness.module.sync(true);
                waitFor(() -> harness.module.mirrorForTest().lastVerified(key) == now.get());

                ScriptedPunishApi.Hit last = bot.lastSuffix("/punishments/sync");
                assertEquals("\"etag-ban\"", last.ifNoneMatch, "it was a conditional poll, answered 304");
            } finally {
                harness.close();
            }
        }
    }

    @Test
    @DisplayName("a failed poll leaves the bans in force")
    void anOutageKeepsEnforcing() throws Exception {
        try (ScriptedPunishApi bot = new ScriptedPunishApi()) {
            bot.syncResponds(ipBanSnapshot(), "\"etag-ban\"");
            PunishmentsHarness harness = gatekeeper(bot, "outage");
            try {
                waitFor(() -> harness.module.mirrorForTest().lastEtag() != null);
                bot.close();

                now.addAndGet(TimeUnit.DAYS.toMillis(3));
                harness.module.sync(true);
                Thread.sleep(300L);

                assertTrue(harness.login(ALT, ALT_NAME, BANNED_IP).isDeny(),
                        "an outage at the bot must not mean nobody is banned");
            } finally {
                harness.close();
            }
        }
    }

    @Test
    @DisplayName("/unban asks the bot when this server's mirror has nothing, and lifts what it names")
    void unbanFallsBackToTheBot() throws Exception {
        try (ScriptedPunishApi bot = new ScriptedPunishApi()) {
            // The bot holds a ban this server's mirror does not: the sync snapshot is empty.
            bot.playerResponds("{\"success\":true,\"data\":{\"punishments\":["
                    + "{\"id\":\"" + BOT_ID + "\",\"type\":\"ban\",\"targetUuid\":\"" + BANNED + "\","
                    + "\"targetName\":\"" + BANNED_NAME + "\",\"reason\":\"griefing\",\"active\":true},"
                    + "{\"id\":\"507f1f77bcf86cd799439012\",\"type\":\"ban\",\"targetUuid\":\"" + BANNED
                    + "\",\"targetName\":\"" + BANNED_NAME + "\",\"active\":false}]}}");
            PunishmentsHarness harness = gatekeeper(bot, "stale");
            try {
                waitFor(() -> harness.module.mirrorForTest().lastEtag() != null);
                harness.platform.join(new FakePlayer(BANNED, BANNED_NAME));
                assertNull(harness.module.mirrorForTest().get("ban:" + BANNED));

                FakeCommandSource console = FakeCommandSource.console();
                harness.module.onStaffCommand(console, "unban", Arrays.asList(BANNED_NAME, "appealed"));
                waitFor(() -> console.wasTold("Revoked"));

                assertTrue(console.wasTold("Revoked 1 punishment(s) for " + BANNED_NAME),
                        console.messageText().toString());
                // The outbox flushes on its own, so the evidence is what reached the bot.
                waitFor(() -> bot.countRevokes() >= 1);
                Thread.sleep(200L);
                assertEquals(1, bot.countRevokes(), "only the row in force, not the revoked one");
                assertNotNull(bot.lastSuffix("/punishments/" + BOT_ID + "/revoke"),
                        "revoked by the bot's own id");
            } finally {
                harness.close();
            }
        }
    }

    @Test
    @DisplayName("/unban says so when the bot has nothing either")
    void unbanWithNothingAnywhere() throws Exception {
        try (ScriptedPunishApi bot = new ScriptedPunishApi()) {
            PunishmentsHarness harness = gatekeeper(bot, "nothing");
            try {
                waitFor(() -> harness.module.mirrorForTest().lastEtag() != null);
                harness.platform.join(new FakePlayer(BANNED, BANNED_NAME));

                FakeCommandSource console = FakeCommandSource.console();
                harness.module.onStaffCommand(console, "unban", Arrays.asList(BANNED_NAME));
                waitFor(() -> console.wasTold("No active ban"));

                assertEquals(0, bot.countRevokes());
                assertNotNull(bot.lastGetContaining("/punishments/player/"), "the bot was asked");
            } finally {
                harness.close();
            }
        }
    }

    @Test
    @DisplayName("/unban says it could not check, rather than \"no active ban\", with no bot to ask")
    void unbanWithNoBotSaysWhy() {
        try (PunishmentsHarness harness =
                new PunishmentsHarness(dataDir.resolve("offline"), ServerRole.GATEKEEPER).enableReplace()) {
            harness.platform.join(new FakePlayer(BANNED, BANNED_NAME));

            FakeCommandSource console = FakeCommandSource.console();
            harness.module.onStaffCommand(console, "unban", Arrays.asList(BANNED_NAME));

            assertTrue(console.wasTold("not connected to check"), console.messageText().toString());
            assertTrue(console.wasTold("Nothing was revoked"));
        }
    }

    @Test
    @DisplayName("/unbanip on an alt lifts the IP ban issued on the other account")
    void unbanIpOnAnAlt() throws Exception {
        try (ScriptedPunishApi bot = new ScriptedPunishApi()) {
            bot.syncResponds(ipBanSnapshot(), "\"etag-ban\"");
            PunishmentsHarness harness = gatekeeper(bot, "unbanip");
            try {
                waitFor(() -> "\"etag-ban\"".equals(harness.module.mirrorForTest().lastEtag()));
                // The alt is refused on the banned address, which is what records it as theirs.
                assertTrue(harness.login(ALT, ALT_NAME, BANNED_IP).isDeny());

                FakeCommandSource unbanOnAlt = FakeCommandSource.console();
                harness.module.onStaffCommand(unbanOnAlt, "unban", Arrays.asList(ALT_NAME));
                waitFor(() -> unbanOnAlt.wasTold("No active ban"));
                assertEquals(0, bot.countRevokes(),
                        "/unban on the alt finds nothing: the alt has no ban of its own");

                FakeCommandSource console = FakeCommandSource.console();
                harness.module.onStaffCommand(console, "unbanip", Arrays.asList(ALT_NAME, "shared", "wifi"));

                assertTrue(console.wasTold("Revoked 1 punishment(s) for " + BANNED_NAME),
                        console.messageText().toString());
                assertNull(harness.module.mirrorForTest().get("ipban:" + PunishmentIp.hash(BANNED_IP, SALT)));
                waitFor(() -> bot.countRevokes() >= 1);
                Thread.sleep(200L);
                assertEquals(1, bot.countRevokes());
                ScriptedPunishApi.Hit revoke = bot.lastSuffix("/punishments/" + BOT_ID + "/revoke");
                assertNotNull(revoke, "the IP ban is revoked by the bot's own id");
                Payload body = Payload.parse(revoke.body);
                assertEquals("ipban", body.string("type", ""));
                assertEquals("shared wifi", body.string("reason", ""));
                assertFalse(harness.login(ALT, ALT_NAME, BANNED_IP).isDeny(), "the alt gets in");
                assertFalse(harness.login(BANNED, BANNED_NAME, BANNED_IP).isDeny(),
                        "and so does the account it was issued on: the address is what was banned");
            } finally {
                harness.close();
            }
        }
    }

    @Test
    @DisplayName("/unbanip takes the address itself")
    void unbanIpByAddress() throws Exception {
        try (ScriptedPunishApi bot = new ScriptedPunishApi()) {
            bot.syncResponds(ipBanSnapshot(), "\"etag-ban\"");
            PunishmentsHarness harness = gatekeeper(bot, "byaddress");
            try {
                waitFor(() -> "\"etag-ban\"".equals(harness.module.mirrorForTest().lastEtag()));

                FakeCommandSource console = FakeCommandSource.console();
                harness.module.onStaffCommand(console, "unbanip", Arrays.asList(BANNED_IP));

                assertTrue(console.wasTold("Revoked 1 punishment(s) for " + BANNED_NAME),
                        console.messageText().toString());
                assertFalse(harness.login(ALT, ALT_NAME, BANNED_IP).isDeny());
            } finally {
                harness.close();
            }
        }
    }

    @Test
    @DisplayName("/unbanip on an address with no IP ban says so and queues nothing")
    void unbanIpWithNothingToLift() throws Exception {
        try (ScriptedPunishApi bot = new ScriptedPunishApi()) {
            bot.syncResponds(ipBanSnapshot(), "\"etag-ban\"");
            PunishmentsHarness harness = gatekeeper(bot, "clean");
            try {
                waitFor(() -> harness.module.mirrorForTest().lastEtag() != null);
                harness.login(ALT, ALT_NAME, "198.51.100.20");

                FakeCommandSource console = FakeCommandSource.console();
                harness.module.onStaffCommand(console, "unbanip", Arrays.asList(ALT_NAME));

                assertTrue(console.wasTold("No active IP ban on " + ALT_NAME + "'s address"),
                        console.messageText().toString());
                assertTrue(harness.module.outboxForTest().isEmpty());
                assertEquals(0, bot.countRevokes());
                assertTrue(harness.login(BANNED, BANNED_NAME, BANNED_IP).isDeny(),
                        "the ban on the other address is untouched");
            } finally {
                harness.close();
            }
        }
    }

    @Test
    @DisplayName("/unbanip names the banned account only to a holder of the dupeip node")
    void unbanIpKeepsTheAltLinkBehindDupeip() throws Exception {
        try (ScriptedPunishApi bot = new ScriptedPunishApi()) {
            bot.syncResponds(ipBanSnapshot(), "\"etag-ban\"");
            PunishmentsHarness harness = gatekeeper(bot, "nolink");
            try {
                waitFor(() -> "\"etag-ban\"".equals(harness.module.mirrorForTest().lastEtag()));
                harness.login(ALT, ALT_NAME, BANNED_IP);

                FakeCommandSource moderator = FakeCommandSource.player("Mod")
                        .grant(PunishmentPermissions.nodeFor("unbanip"));
                harness.module.onStaffCommand(moderator, "unbanip", Arrays.asList(ALT_NAME));

                assertTrue(moderator.wasTold("Revoked 1 punishment(s) for " + ALT_NAME + "'s address"),
                        moderator.messageText().toString());
                for (String line : moderator.messageText()) {
                    assertFalse(line.contains(BANNED_NAME), "which account shares the address is "
                            + "what /dupeip answers: " + line);
                }
            } finally {
                harness.close();
            }
        }
    }

    @Test
    @DisplayName("/unbanip takes a Floodgate name with a dot as a player, not an address")
    void unbanIpDotPrefixedNameIsAPlayer() throws Exception {
        try (ScriptedPunishApi bot = new ScriptedPunishApi()) {
            bot.syncResponds(ipBanSnapshot(), "\"etag-ban\"");
            PunishmentsHarness harness = gatekeeper(bot, "floodgate");
            try {
                waitFor(() -> "\"etag-ban\"".equals(harness.module.mirrorForTest().lastEtag()));
                UUID bedrock = UUID.fromString("00000000-0000-0000-0009-01f2e3d4c5b6");
                assertTrue(harness.login(bedrock, ".BedrockAlt", BANNED_IP).isDeny());

                FakeCommandSource console = FakeCommandSource.console();
                harness.module.onStaffCommand(console, "unbanip", Arrays.asList(".BedrockAlt"));

                assertTrue(console.wasTold("Revoked 1 punishment(s) for " + BANNED_NAME),
                        console.messageText().toString());
            } finally {
                harness.close();
            }
        }
    }

    @Test
    @DisplayName("/unbanip <player> on a backend refuses rather than claiming there is no IP ban")
    void unbanIpOnABackendRefuses() {
        try (PunishmentsHarness harness =
                new PunishmentsHarness(dataDir.resolve("backend"), ServerRole.ENFORCER).enableReplace(SALT)) {
            harness.platform.join(new FakePlayer(ALT, ALT_NAME));

            FakeCommandSource console = FakeCommandSource.console();
            harness.module.onStaffCommand(console, "unbanip", Arrays.asList(ALT_NAME));

            assertTrue(console.wasTold("No last address for " + ALT_NAME), console.messageText().toString());
            assertFalse(console.wasTold("No active IP ban"));
        }
    }

    @Test
    @DisplayName("a typed address is read the way the login path records one")
    void addressLiterals() {
        assertEquals("203.0.113.7", HeimdallPunishmentsModule.addressLiteral("203.0.113.7"));
        assertEquals("203.0.113.7", HeimdallPunishmentsModule.addressLiteral(" 203.0.113.7:25565 "));
        assertEquals("203.0.113.7", HeimdallPunishmentsModule.addressLiteral("::ffff:203.0.113.7"));
        assertEquals("2001:db8:0:0:0:0:0:1", HeimdallPunishmentsModule.addressLiteral("2001:db8::1"));
        assertEquals("2001:db8:0:0:0:0:0:1", HeimdallPunishmentsModule.addressLiteral("[2001:db8::1]:25565"));
        assertNull(HeimdallPunishmentsModule.addressLiteral(".BedrockAlt"));
        assertNull(HeimdallPunishmentsModule.addressLiteral("Steve"));
        assertNull(HeimdallPunishmentsModule.addressLiteral("example.com"), "never a DNS lookup");
        assertNull(HeimdallPunishmentsModule.addressLiteral("999.1.1.1"));
    }

    @Test
    @DisplayName("/unbanip has a node of its own")
    void unbanIpHasItsOwnNode() {
        assertEquals("heimdall.punishments.unbanip", PunishmentPermissions.nodeFor("unbanip"));
        assertTrue(HeimdallPunishmentsModule.isRevokeVerb("unbanip"));
    }

    private static List<ScriptedPunishApi.Hit> syncHits(ScriptedPunishApi bot) {
        List<ScriptedPunishApi.Hit> out = new java.util.ArrayList<ScriptedPunishApi.Hit>();
        for (ScriptedPunishApi.Hit hit : bot.hits()) {
            if (hit.path.endsWith("/punishments/sync")) out.add(hit);
        }
        return out;
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        assertTrue(condition.getAsBoolean(), "timed out");
    }
}
