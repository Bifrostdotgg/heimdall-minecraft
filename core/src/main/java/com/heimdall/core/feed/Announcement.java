package com.heimdall.core.feed;

import com.heimdall.core.update.Versions;
import java.util.List;

/** One notice from the feed, already cleaned: plain text, an allowed link or none, a real expiry. */
public final class Announcement {

    /** How loudly it is shown. */
    public enum Severity {
        INFO, WARNING, CRITICAL;

        static Severity parse(String raw) {
            if ("info".equals(raw)) {
                return INFO;
            }
            if ("warning".equals(raw)) {
                return WARNING;
            }
            if ("critical".equals(raw)) {
                return CRITICAL;
            }
            return null;
        }
    }

    private final String id;
    private final Severity severity;
    private final String title;
    private final String body;
    private final String link;
    private final long expiresAtMs;
    private final String minVersion;
    private final String maxVersion;
    private final List<String> platforms;
    private final List<String> roles;

    Announcement(String id, Severity severity, String title, String body, String link,
            long expiresAtMs, String minVersion, String maxVersion, List<String> platforms,
            List<String> roles) {
        this.id = id;
        this.severity = severity;
        this.title = title;
        this.body = body;
        this.link = link;
        this.expiresAtMs = expiresAtMs;
        this.minVersion = minVersion;
        this.maxVersion = maxVersion;
        this.platforms = platforms;
        this.roles = roles;
    }

    public String id() {
        return id;
    }

    public Severity severity() {
        return severity;
    }

    public String title() {
        return title;
    }

    public String body() {
        return body;
    }

    /** An allowed link, or {@code null}. */
    public String link() {
        return link;
    }

    public long expiresAtMs() {
        return expiresAtMs;
    }

    public boolean expired(long nowMs) {
        return nowMs >= expiresAtMs;
    }

    /** Whether this server is one the announcement is for. An empty target list means all. */
    public boolean appliesTo(Audience audience) {
        if (minVersion != null && Versions.compare(audience.version(), minVersion) < 0) {
            return false;
        }
        if (maxVersion != null && Versions.compare(audience.version(), maxVersion) > 0) {
            return false;
        }
        if (!platforms.isEmpty() && !platforms.contains(audience.platform())) {
            return false;
        }
        return roles.isEmpty() || (audience.role() != null && roles.contains(audience.role()));
    }
}
