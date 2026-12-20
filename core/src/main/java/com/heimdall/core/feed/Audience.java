package com.heimdall.core.feed;

import com.heimdall.core.config.ServerRole;

/**
 * What an announcement's targets are matched against: this server's version, platform family and
 * role. Matching happens here, in the plugin, so the fetch itself says nothing about the server.
 */
public final class Audience {

    public static final String BUKKIT = "bukkit";
    public static final String VELOCITY = "velocity";
    public static final String BUNGEE = "bungee";

    private final String version;
    private final String platform;
    private final String role;

    public Audience(String version, String platform, String role) {
        this.version = version;
        this.platform = platform;
        this.role = role;
    }

    public Audience(String version, String platform, ServerRole role) {
        this(version, platform, roleName(role));
    }

    /**
     * The feed's name for a role: a gatekeeper is a {@code proxy}, an enforcer a {@code backend}.
     * A role not yet decided has no name, and matches only announcements that target no role.
     */
    public static String roleName(ServerRole role) {
        if (role == null) {
            return null;
        }
        switch (role) {
            case GATEKEEPER:
                return "proxy";
            case ENFORCER:
                return "backend";
            case STANDALONE:
                return "standalone";
            default:
                return null;
        }
    }

    public String version() {
        return version;
    }

    public String platform() {
        return platform;
    }

    public String role() {
        return role;
    }
}
