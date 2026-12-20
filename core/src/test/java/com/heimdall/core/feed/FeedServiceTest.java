package com.heimdall.core.feed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.config.ServerRole;
import com.heimdall.core.json.Payload;
import com.heimdall.core.log.RecordingLogger;
import com.heimdall.core.text.Msg;
import com.heimdall.core.update.FleetControls;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FeedServiceTest {

    /** Signed by license-system/lib/plugin-feed-signing.ts (Node), to prove the two halves agree. */
    static final String NODE_PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEQf7EVCbQAdq4kPj6nrjVG637e9izCq2vaZ+KXyNdPepn7ceRVclC2EBHl7psmAntasfBbI5o8+FR+ObQlv5K6A==";
    static final String NODE_ENVELOPE = "{\"format\":\"heimdall-plugin-feed\",\"keyId\":\"fixture-1\",\"payload\":\"eyJzY2hlbWEiOjEsInNlcmlhbCI6NywiaXNzdWVkQXQiOiIyMDI2LTEyLTIwVDEyOjAwOjAwLjAwMFoiLCJhdXRvVXBkYXRlIjp7InBhdXNlZCI6dHJ1ZSwiYmxvY2tlZFZlcnNpb25zIjpbIjMuMS4wIl0sInVyZ2VudFZlcnNpb25zIjpbXSwibWluaW11bVZlcnNpb24iOiIzLjAuMiJ9LCJhbm5vdW5jZW1lbnRzIjpbeyJpZCI6ImhlbGxvIiwic2V2ZXJpdHkiOiJpbmZvIiwidGl0bGUiOiJTaWduZWQgYnkgdGhlIGxpY2Vuc2Ugc3lzdGVtIiwiYm9keSI6IlR3byBsaW5lc1xuaGVyZS4iLCJleHBpcmVzQXQiOiIyMDk5LTAxLTAxVDAwOjAwOjAwLjAwMFoifV19\",\"signature\":\"MEQCIBDbntnyHvombwWMvcQZ0ZOGrMQBFLsXwdN8jHFU6Mc4AiB5gzTuE8EXbXEJwZkfSdZwuTzTeGEOh9PcuxYLd42mcw==\"}";

    static final long NOW = java.time.Instant.parse("2026-12-20T12:00:00Z").toEpochMilli();
    static final String LATER = "2027-01-20T12:00:00.000Z";

    @TempDir
    Path dir;

    final RecordingLogger logger = new RecordingLogger(true);
    KeyPair pair;
    Map<String, PublicKey> keys;
    final Deque<Object> answers = new ArrayDeque<Object>();
    final List<String> sentEtags = new ArrayList<String>();
    final AtomicBoolean enabled = new AtomicBoolean(true);
    final AtomicLong clock = new AtomicLong(NOW);
    final List<FakeAdmin> online = new ArrayList<FakeAdmin>();
    String version = "3.1.0";

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        pair = generator.generateKeyPair();
        keys = new HashMap<String, PublicKey>();
        keys.put("k1", pair.getPublic());
    }

    FeedService service() {
        return new FeedService(logger, dir, new FeedFetcher() {
            @Override
            public Result fetch(String etag) throws IOException {
                sentEtags.add(etag);
                Object next = answers.isEmpty() ? new IOException("no answer queued") : answers.poll();
                if (next instanceof IOException) {
                    throw (IOException) next;
                }
                return (Result) next;
            }
        }, keys, () -> new Audience(version, Audience.VELOCITY, ServerRole.GATEKEEPER),
                enabled::get, clock::get, new FeedService.Admins() {
                    @Override
                    public Collection<FeedService.Recipient> online() {
                        return new ArrayList<FeedService.Recipient>(online);
                    }
                }, () -> "hd", new Random(1));
    }

    String sign(String payloadJson) throws Exception {
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(pair.getPrivate());
        byte[] bytes = payloadJson.getBytes(StandardCharsets.UTF_8);
        signer.update(bytes);
        return Payload.builder()
                .put("format", SignedFeed.FORMAT)
                .put("keyId", "k1")
                .put("payload", Base64.getEncoder().encodeToString(bytes))
                .put("signature", Base64.getEncoder().encodeToString(signer.sign()))
                .build().toJson();
    }

    static String announcement(String id, String severity) {
        return "{\"id\":\"" + id + "\",\"severity\":\"" + severity + "\",\"title\":\"Title " + id
                + "\",\"body\":\"Body\",\"expiresAt\":\"" + LATER + "\"}";
    }

    static String payload(long serial, String autoUpdate, String... announcements) {
        return "{\"schema\":1,\"serial\":" + serial + ",\"issuedAt\":\"x\",\"autoUpdate\":"
                + autoUpdate + ",\"announcements\":[" + String.join(",", announcements) + "]}";
    }

    void queue(String body, String etag) {
        answers.add(new FeedFetcher.Result(FeedFetcher.Result.Kind.BODY, body, etag));
    }

    static List<String> text(List<Component> lines) {
        List<String> out = new ArrayList<String>();
        for (Component line : lines) {
            out.add(Msg.toLegacy(line).replaceAll("\u00a7.", ""));
        }
        return out;
    }

    static final class FakeAdmin implements FeedService.Recipient {
        final UUID id = UUID.randomUUID();
        final List<Component> got = new ArrayList<Component>();

        @Override
        public UUID uuid() {
            return id;
        }

        @Override
        public void send(Component line) {
            got.add(line);
        }
    }

    @Nested
    @DisplayName("signature and format")
    class Signing {

        @Test
        @DisplayName("a feed signed by the license system's Node code verifies and parses here")
        void nodeInterop() throws Exception {
            Map<String, PublicKey> nodeKeys = FeedKeys.decode(
                    Collections.singletonMap("fixture-1", NODE_PUBLIC_KEY));
            PluginFeed feed = PluginFeed.parse(SignedFeed.open(NODE_ENVELOPE, nodeKeys));
            assertEquals(7, feed.serial());
            assertTrue(feed.paused());
            assertTrue(feed.blocked("v3.1.0"));
            assertEquals("3.0.2", feed.minimumVersion());
            assertEquals("Two lines\nhere.", feed.announcements().get(0).body());
        }

        @Test
        @DisplayName("a changed payload, an unknown key or another format is refused")
        void refused() throws Exception {
            String good = sign(payload(1, "{}"));
            Payload env = Payload.parse(good);
            String tampered = env.toBuilder().put("payload", Base64.getEncoder().encodeToString(
                    payload(2, "{}").getBytes(StandardCharsets.UTF_8))).build().toJson();
            assertThrows(FeedRejectedException.class, () -> SignedFeed.open(tampered, keys));
            assertThrows(FeedRejectedException.class, () -> SignedFeed.open(
                    env.toBuilder().put("keyId", "other").build().toJson(), keys));
            assertThrows(FeedRejectedException.class, () -> SignedFeed.open(
                    env.toBuilder().put("format", "x").build().toJson(), keys));
            assertThrows(FeedRejectedException.class, () -> SignedFeed.open(
                    env.toBuilder().put("signature", "AAAA").build().toJson(), keys));
            assertThrows(FeedRejectedException.class, () -> SignedFeed.open("<html>", keys));
            assertEquals(payload(1, "{}"), SignedFeed.open(good, keys));
        }

        @Test
        @DisplayName("the shipped key set decodes in full")
        void shippedKeysDecode() {
            // Every compiled-in constant must decode, or that key silently trusts nothing.
            assertEquals(FeedKeys.compiledCount(), FeedKeys.official().size());
        }

        @Test
        @DisplayName("an unknown schema or a missing serial is refused")
        void schema() {
            assertThrows(FeedRejectedException.class, () -> PluginFeed.parse("{\"schema\":2,\"serial\":1}"));
            assertThrows(FeedRejectedException.class, () -> PluginFeed.parse("{\"schema\":1}"));
        }
    }

    @Nested
    @DisplayName("reading")
    class Reading {

        @Test
        @DisplayName("text is stripped of formatting and control characters and capped")
        void plainText() throws Exception {
            String body = "a\u00a7cb\u0007c\td" + new String(new char[500]).replace('\u0000', 'x');
            PluginFeed feed = PluginFeed.parse(payload(1, "{}",
                    "{\"id\":\"x\",\"severity\":\"info\",\"title\":\"\u00a74Red\",\"body\":\""
                            + body + "\",\"expiresAt\":\"" + LATER + "\"}"));
            Announcement a = feed.announcements().get(0);
            assertEquals("4Red", a.title());
            PluginFeed lines = PluginFeed.parse(payload(1, "{}",
                    "{\"id\":\"y\",\"severity\":\"info\",\"title\":\"one\\ntwo\",\"body\":\"a\u2028b\","
                            + "\"expiresAt\":\"" + LATER + "\"}"));
            assertEquals("one two", lines.announcements().get(0).title());
            assertEquals("ab", lines.announcements().get(0).body());
            assertTrue(a.body().startsWith("acbc d"), a.body());
            assertEquals(PluginFeed.MAX_BODY, a.body().length());
        }

        @Test
        @DisplayName("links off the allow-list are dropped, the announcement kept")
        void links() throws Exception {
            assertTrue(PluginFeed.allowedLink("https://heimdall.gg/docs"));
            assertTrue(PluginFeed.allowedLink("https://docs.bifrost.gg/"));
            assertTrue(PluginFeed.allowedLink("https://github.com/Bifrostdotgg/heimdall-minecraft"));
            assertFalse(PluginFeed.allowedLink("https://heimdall.gg.evil.com/"));
            assertFalse(PluginFeed.allowedLink("https://github.com/evil/heimdall"));
            assertFalse(PluginFeed.allowedLink("http://heimdall.gg/"));
            assertFalse(PluginFeed.allowedLink("https://heimdall.gg:444/"));
            assertFalse(PluginFeed.allowedLink("https://a@heimdall.gg/"));
            assertFalse(PluginFeed.allowedLink("https://github.com/Bifrostdotgg/../evil/x"));
            assertFalse(PluginFeed.allowedLink("https://github.com/Bifrostdotgg/%2e%2e/evil"));
            assertFalse(PluginFeed.allowedLink("https://github.com/Bifrostdotgg/"));
            assertFalse(PluginFeed.allowedLink("https://heimdall.gg/\u202Egpj.exe"));
            assertFalse(PluginFeed.allowedLink("https://heimdall.gg\\@evil.com/"));
            PluginFeed feed = PluginFeed.parse(payload(1, "{}",
                    "{\"id\":\"x\",\"severity\":\"info\",\"title\":\"T\",\"link\":\"https://evil.example/\","
                            + "\"expiresAt\":\"" + LATER + "\"}"));
            assertNull(feed.announcements().get(0).link());
        }

        @Test
        @DisplayName("bad entries are dropped, not the feed; at most 20 are kept")
        void badEntries() throws Exception {
            List<String> many = new ArrayList<String>();
            many.add("{\"id\":\"Bad Id\",\"severity\":\"info\",\"title\":\"T\",\"expiresAt\":\"" + LATER + "\"}");
            many.add("{\"id\":\"noexpiry\",\"severity\":\"info\",\"title\":\"T\"}");
            many.add("{\"id\":\"loud\",\"severity\":\"loud\",\"title\":\"T\",\"expiresAt\":\"" + LATER + "\"}");
            for (int i = 0; i < 25; i++) {
                many.add(announcement("a" + i, "info"));
            }
            PluginFeed feed = PluginFeed.parse(payload(1, "{}", many.toArray(new String[0])));
            assertEquals(PluginFeed.MAX_ANNOUNCEMENTS, feed.announcements().size());
            assertEquals("a0", feed.announcements().get(0).id());
        }

        @Test
        @DisplayName("targets match version range, platform and role")
        void targets() throws Exception {
            PluginFeed feed = PluginFeed.parse(payload(1, "{}",
                    "{\"id\":\"old\",\"severity\":\"info\",\"title\":\"T\",\"expiresAt\":\"" + LATER
                            + "\",\"targets\":{\"maxVersion\":\"3.0.9\"}}",
                    "{\"id\":\"paper\",\"severity\":\"info\",\"title\":\"T\",\"expiresAt\":\"" + LATER
                            + "\",\"targets\":{\"platforms\":[\"bukkit\"]}}",
                    "{\"id\":\"proxy\",\"severity\":\"info\",\"title\":\"T\",\"expiresAt\":\"" + LATER
                            + "\",\"targets\":{\"roles\":[\"proxy\"],\"minVersion\":\"3.1.0\"}}",
                    "{\"id\":\"gone\",\"severity\":\"info\",\"title\":\"T\",\"expiresAt\":\"2020-01-01T00:00:00Z\"}"));
            Audience velocity = new Audience("3.1.0", Audience.VELOCITY, ServerRole.GATEKEEPER);
            List<Announcement> live = feed.live(velocity, NOW);
            assertEquals(1, live.size());
            assertEquals("proxy", live.get(0).id());
            Audience backend = new Audience("3.0.2", Audience.BUKKIT, ServerRole.ENFORCER);
            assertEquals(2, feed.live(backend, NOW).size());
            assertNull(Audience.roleName(ServerRole.AUTO));
        }
    }

    @Nested
    @DisplayName("polling")
    class Polling {

        @Test
        @DisplayName("a new feed is persisted, its controls apply, and a restart reads it back")
        void acceptAndReload() throws Exception {
            FeedService svc = service();
            svc.loadAtStart();
            assertSame(FleetControls.NONE, svc.controls());
            queue(sign(payload(3, "{\"paused\":true,\"blockedVersions\":[\"3.1.1\"]}")), "\"e1\"");
            svc.poll();
            assertTrue(svc.controls().paused());
            assertTrue(svc.controls().blocked("3.1.1"));

            FeedService restarted = service();
            restarted.loadAtStart();
            assertEquals(3, restarted.serial());
            answers.add(new FeedFetcher.Result(FeedFetcher.Result.Kind.NOT_MODIFIED, null, "\"e1\""));
            restarted.poll();
            assertEquals("\"e1\"", sentEtags.get(sentEtags.size() - 1));
            assertTrue(restarted.controls().paused());
        }

        @Test
        @DisplayName("a lower serial is a replay and is ignored")
        void replay() throws Exception {
            FeedService svc = service();
            svc.loadAtStart();
            queue(sign(payload(5, "{}")), "\"a\"");
            svc.poll();
            queue(sign(payload(4, "{\"paused\":true}")), "\"b\"");
            svc.poll();
            assertEquals(5, svc.serial());
            assertFalse(svc.controls().paused());
        }

        @Test
        @DisplayName("an unsigned, badly signed or unreachable feed keeps the last good one")
        void keepsLastGood() throws Exception {
            FeedService svc = service();
            svc.loadAtStart();
            queue(sign(payload(1, "{\"paused\":true}")), null);
            svc.poll();
            queue("{\"format\":\"heimdall-plugin-feed\",\"keyId\":\"k1\",\"payload\":\"e30=\",\"signature\":\"AA==\"}", null);
            svc.poll();
            answers.add(new IOException("down"));
            svc.poll();
            assertTrue(svc.controls().paused());
        }

        @Test
        @DisplayName("a hand-edited stored feed is ignored at start, and its ETag dropped")
        void tamperedStore() throws Exception {
            FeedService svc = service();
            svc.loadAtStart();
            queue(sign(payload(2, "{\"paused\":true}")), "\"e\"");
            svc.poll();
            Files.write(dir.resolve(FeedService.ENVELOPE_FILE), "{}".getBytes(StandardCharsets.UTF_8));
            FeedService restarted = service();
            restarted.loadAtStart();
            assertSame(FleetControls.NONE, restarted.controls());
            queue(sign(payload(2, "{\"paused\":true}")), "\"e\"");
            restarted.poll();
            assertNull(sentEtags.get(sentEtags.size() - 1));
            assertTrue(restarted.controls().paused());
        }

        @Test
        @DisplayName("a stored feed older than the highest accepted serial is not used at start")
        void olderStoredFeed() throws Exception {
            FeedService svc = service();
            svc.loadAtStart();
            String old = sign(payload(2, "{\"paused\":true}"));
            queue(old, "\"e2\"");
            svc.poll();
            queue(sign(payload(3, "{}")), "\"e3\"");
            svc.poll();
            Files.write(dir.resolve(FeedService.ENVELOPE_FILE), old.getBytes(StandardCharsets.UTF_8));
            FeedService restarted = service();
            restarted.loadAtStart();
            assertSame(FleetControls.NONE, restarted.controls());
        }

        @Test
        @DisplayName("a closed poll's late answer changes nothing")
        void closedIgnoresLateAnswer() throws Exception {
            FeedService svc = service();
            svc.loadAtStart();
            java.util.concurrent.ScheduledThreadPoolExecutor scheduler =
                    new java.util.concurrent.ScheduledThreadPoolExecutor(1);
            try {
                svc.start(scheduler, Runnable::run).close();
            } finally {
                scheduler.shutdownNow();
            }
            queue(sign(payload(1, "{\"paused\":true}")), null);
            svc.poll();
            assertSame(FleetControls.NONE, svc.controls());
        }

        @Test
        @DisplayName("turned off: no fetch, no controls, nothing shown")
        void disabled() throws Exception {
            FeedService svc = service();
            svc.loadAtStart();
            queue(sign(payload(1, "{\"paused\":true}", announcement("a", "info"))), null);
            svc.poll();
            enabled.set(false);
            int before = sentEtags.size();
            svc.poll();
            assertEquals(before, sentEtags.size());
            assertSame(FleetControls.NONE, svc.controls());
            assertTrue(svc.joinLines(UUID.randomUUID()).isEmpty());
        }
    }

    @Nested
    @DisplayName("who is told")
    class Telling {

        @Test
        @DisplayName("online admins are told a new announcement once, and a joining admin once")
        void once() throws Exception {
            FakeAdmin here = new FakeAdmin();
            online.add(here);
            FeedService svc = service();
            svc.loadAtStart();
            queue(sign(payload(1, "{}", announcement("a", "info"))), null);
            svc.poll();
            assertTrue(text(here.got).get(0).contains("Title a"));
            int told = here.got.size();
            queue(sign(payload(2, "{}", announcement("a", "info"), announcement("b", "warning"))), null);
            svc.poll();
            assertEquals(told + 2, here.got.size()); // only b: header and body
            assertTrue(svc.joinLines(here.id).isEmpty());

            UUID later = UUID.randomUUID();
            assertEquals(4, svc.joinLines(later).size());
            assertTrue(svc.joinLines(later).isEmpty());
        }

        @Test
        @DisplayName("critical repeats on every join until dismissed")
        void critical() throws Exception {
            FeedService svc = service();
            svc.loadAtStart();
            queue(sign(payload(1, "{}", announcement("cve", "critical"))), null);
            svc.poll();
            UUID admin = UUID.randomUUID();
            assertFalse(svc.joinLines(admin).isEmpty());
            List<String> again = text(svc.joinLines(admin));
            assertTrue(again.get(again.size() - 1).contains("/hd news dismiss cve"));
            assertFalse(svc.dismiss(admin, "nope"));
            assertTrue(svc.dismiss(admin, "cve"));
            assertTrue(svc.joinLines(admin).isEmpty());

            FeedService restarted = service();
            restarted.loadAtStart();
            assertTrue(restarted.joinLines(admin).isEmpty());
        }

        @Test
        @DisplayName("a blocked or too-old running version gets the update notice")
        void versionNotice() throws Exception {
            version = "3.0.1";
            FeedService svc = service();
            svc.loadAtStart();
            queue(sign(payload(1, "{\"minimumVersion\":\"3.0.2\"}")), null);
            svc.poll();
            List<String> lines = text(svc.joinLines(UUID.randomUUID()));
            assertEquals(1, lines.size());
            assertTrue(lines.get(0).contains("older than 3.0.2"));
            assertTrue(text(svc.newsLines()).get(0).contains("/hd update"));
        }

        @Test
        @DisplayName("/hd news says when nothing has arrived and why")
        void newsWhenEmpty() {
            FeedService svc = service();
            svc.loadAtStart();
            assertTrue(text(svc.newsLines()).get(0).startsWith("No announcements have been received"));
            answers.add(new IOException("connect timed out"));
            svc.poll();
            assertTrue(text(svc.newsLines()).get(0).contains("connect timed out"));
            enabled.set(false);
            assertTrue(text(svc.newsLines()).get(0).contains("announcementsEnabled: false"));
        }
    }
}
