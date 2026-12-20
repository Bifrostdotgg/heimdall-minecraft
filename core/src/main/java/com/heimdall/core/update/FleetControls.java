package com.heimdall.core.update;

/**
 * The switches Bifrost can flip for every server's automatic updater at once, without a release
 * (departure D94). They arrive in the signed announcement feed; this interface is all the updater
 * sees of it.
 *
 * <p>Every one of them can only <em>hold back</em> or <em>hurry</em> an install the server already
 * opted into. None can make a server install something it would not have installed by hand, and
 * none applies to {@code /hd update}.
 *
 * <p>Implementations answer from the last feed that verified. "Never fetched" is {@link #NONE}: a
 * feed outage alone must not stop updates, because a server that cannot reach the feed may well be
 * the one that needs the fix.
 */
public interface FleetControls {

    /** No feed: nothing paused, nothing blocked, nothing urgent. */
    FleetControls NONE = new FleetControls() {
        @Override
        public boolean paused() {
            return false;
        }

        @Override
        public boolean blocked(String version) {
            return false;
        }

        @Override
        public boolean urgent(String version) {
            return false;
        }
    };

    /** Whether automatic installs are paused fleet-wide. */
    boolean paused();

    /** Whether {@code version} must never be installed automatically. */
    boolean blocked(String version);

    /** Whether {@code version} may skip the soak period (a security fix). */
    boolean urgent(String version);
}
