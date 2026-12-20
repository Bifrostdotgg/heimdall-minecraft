package com.heimdall.core.update;

import java.util.Locale;

/**
 * What the plugin does on its own when a newer stable release is published (departure D94).
 *
 * <p>Set with {@code /hd autoupdate <mode>} and stored in {@code bootstrap.yml} as
 * {@code updatesAuto}. {@link #UNSET} and {@link #OFF} install nothing alike; the difference is
 * that an admin who never chose is reminded the setting exists, and one who chose {@code off} is
 * not.
 */
public enum AutoUpdateMode {

    /** Nothing chosen yet. Installs nothing, and admins are reminded that they can opt in. */
    UNSET(""),

    /** Chosen off: installs nothing and reminds nobody. */
    OFF("off"),

    /** Downloads, verifies and installs for the next restart, and tells admins it is waiting. */
    RESTART("restart"),

    /**
     * {@link #RESTART}, and also swaps the release in live the next time nobody is online. Boot
     * counts: the first check runs as the server starts.
     */
    EMPTY("empty"),

    /**
     * {@link #RESTART}, and also swaps the release in live as soon as it is installed, players online
     * or not. Nobody is disconnected; logins wait a few seconds while the swap runs.
     */
    LIVE("live");

    private final String wireName;

    AutoUpdateMode(String wireName) {
        this.wireName = wireName;
    }

    /** The spelling in {@code bootstrap.yml} and on the command line; {@code ""} for unset. */
    public String wireName() {
        return wireName;
    }

    /** Whether this mode installs anything by itself. */
    public boolean installs() {
        return this == RESTART || this == EMPTY || this == LIVE;
    }

    /** Whether this mode swaps a release in live, at some point, after installing it. */
    public boolean swapsLive() {
        return this == EMPTY || this == LIVE;
    }

    /**
     * Reads a stored or typed value. Blank is {@link #UNSET}; anything unrecognised is
     * {@code fallback}, so a typo in {@code bootstrap.yml} never turns installing on.
     */
    public static AutoUpdateMode parse(String raw, AutoUpdateMode fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return UNSET;
        }
        String wanted = raw.trim().toLowerCase(Locale.ROOT);
        for (AutoUpdateMode mode : values()) {
            if (mode != UNSET && mode.wireName.equals(wanted)) {
                return mode;
            }
        }
        return fallback;
    }
}
