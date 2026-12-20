package com.heimdall.core.feed;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.BuildConstants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A release build must trust at least one feed key. Without one every feed is refused, so a server
 * that opted into automatic updates could never be paused or kept off a bad release, which is the
 * whole point of the feed (departure D94). Development builds are SNAPSHOTs and are exempt; the
 * release workflow builds with -Pversion=<tag>, so it fails here until a key is compiled in.
 */
class FeedKeysReleaseTest {

    @Test
    @DisplayName("a release build has a feed key compiled in")
    void releaseHasAKey() {
        if (BuildConstants.VERSION.contains("SNAPSHOT")) {
            return;
        }
        assertTrue(FeedKeys.compiledCount() > 0, "FeedKeys is empty: generate a key with the "
                + "license system's scripts/plugin-feed-keygen.ts and compile its public half in");
        assertTrue(FeedKeys.official().size() == FeedKeys.compiledCount(),
                "a compiled-in feed key does not decode");
    }
}
