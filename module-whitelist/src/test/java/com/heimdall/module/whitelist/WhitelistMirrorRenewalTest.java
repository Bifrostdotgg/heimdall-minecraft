package com.heimdall.module.whitelist;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.http.HeimdallApi;
import com.heimdall.core.json.Payload;
import com.heimdall.core.mirror.MirrorPolicy;
import com.heimdall.core.mirror.MirrorStore;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A 304 from {@code whitelist/sync} renews the mirror, rather than only stamping the sync time.
 *
 * <p>The mirror's default window is 60 minutes. Before the renewal a server whose whitelist did not
 * change ran its whole mirror out an hour after the last change, while every poll answered 304,
 * so an outage after that refused every whitelisted player the pre-warm was there to protect.
 */
class WhitelistMirrorRenewalTest {

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private final LongSupplier clock = new LongSupplier() {
        @Override
        public long getAsLong() {
            return now.get();
        }
    };

    private WhitelistMirrorService service(WhitelistHarness h, Path dir) {
        final WhitelistSettings settings = new WhitelistSettings(Payload.empty());
        MirrorStore<String> mirror = MirrorStore.builder(
                        h.logger, dir.resolve("renewal-mirror.json"), String.class)
                .policy(MirrorPolicy.builder()
                        .windowMs(settings.cacheWindowMs())
                        .maxExtensionHours(settings.maxExtensionHours())
                        .saveDebounceMs(0)
                        .clock(clock)
                        .build())
                .open();
        return new WhitelistMirrorService(h.logger, new HeimdallApi(h.apiClient), mirror,
                new Supplier<WhitelistSettings>() {
                    @Override
                    public WhitelistSettings get() {
                        return settings;
                    }
                });
    }

    @Test
    @DisplayName("entries outlive the 60 minute window, and the 24 hour ceiling, while polls say 304")
    void renewedByEvery304(@TempDir Path dir) {
        try (WhitelistHarness h = WhitelistHarness.standalone(dir)) {
            h.enableWith(Payload.empty());
            WhitelistMirrorService service = service(h, dir);
            service.syncNow();
            UUID allowed = UUID.fromString(WhitelistHarness.ALLOWED);
            assertTrue(service.isWhitelisted(allowed), "the first poll is a full one");

            // A poll every five minutes for 25 hours, every one a 304.
            for (int i = 0; i < 25 * 12; i++) {
                now.addAndGet(TimeUnit.MINUTES.toMillis(5));
                service.syncNow();
            }

            assertTrue(service.isWhitelisted(allowed));
            assertFalse(service.stats().contains("etag=none"), service.stats());
        }
    }

    @Test
    @DisplayName("the control: with no poll, the same mirror runs out after its window")
    void withoutPollsItRunsOut(@TempDir Path dir) {
        try (WhitelistHarness h = WhitelistHarness.standalone(dir)) {
            h.enableWith(Payload.empty());
            WhitelistMirrorService service = service(h, dir);
            service.syncNow();

            now.addAndGet(TimeUnit.MINUTES.toMillis(61));

            assertFalse(service.isWhitelisted(UUID.fromString(WhitelistHarness.ALLOWED)));
            assertEquals(true, service.stats().contains("etag=none"),
                    "and the tag goes with it, so the next poll is a full one: " + service.stats());
        }
    }
}
