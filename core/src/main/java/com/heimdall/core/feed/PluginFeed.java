package com.heimdall.core.feed;

import com.heimdall.core.json.Payload;
import com.heimdall.core.update.FleetControls;
import com.heimdall.core.update.Versions;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A verified feed, read into the only things the plugin acts on: announcements and the four
 * auto-update switches. Every other field is ignored, so the format can grow without an old plugin
 * misreading it.
 *
 * <p>Read defensively even though it is signed: a bad entry is dropped rather than failing the
 * feed, text is stripped of formatting codes and control characters, and every list is capped.
 */
public final class PluginFeed implements FleetControls {

    public static final int SCHEMA = 1;
    static final int MAX_ANNOUNCEMENTS = 20;
    static final int MAX_VERSIONS = 50;
    static final int MAX_TITLE = 80;
    static final int MAX_BODY = 400;
    static final int MAX_LINK = 200;

    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");
    private static final Pattern GITHUB_PATH = Pattern.compile("/bifrostdotgg/[a-z0-9._-]+(/.*)?");
    private static final Set<String> PLATFORMS = new HashSet<String>(
            java.util.Arrays.asList(Audience.BUKKIT, Audience.VELOCITY, Audience.BUNGEE));
    private static final Set<String> ROLES = new HashSet<String>(
            java.util.Arrays.asList("proxy", "backend", "standalone"));

    private final long serial;
    private final boolean paused;
    private final List<String> blockedVersions;
    private final List<String> urgentVersions;
    private final String minimumVersion;
    private final List<Announcement> announcements;

    private PluginFeed(long serial, boolean paused, List<String> blockedVersions,
            List<String> urgentVersions, String minimumVersion, List<Announcement> announcements) {
        this.serial = serial;
        this.paused = paused;
        this.blockedVersions = blockedVersions;
        this.urgentVersions = urgentVersions;
        this.minimumVersion = minimumVersion;
        this.announcements = announcements;
    }

    /**
     * Reads a verified payload.
     *
     * @throws FeedRejectedException when it is not a schema this build reads, or has no serial
     */
    public static PluginFeed parse(String payloadText) throws FeedRejectedException {
        Payload payload = Payload.parse(payloadText);
        if (payload.intValue("schema", -1) != SCHEMA) {
            throw new FeedRejectedException("feed schema " + payload.string("schema", "(none)")
                    + " is not one this build reads");
        }
        long serial = payload.longValue("serial", -1L);
        if (serial < 1) {
            throw new FeedRejectedException("the feed has no serial");
        }
        Payload auto = payload.child("autoUpdate");
        List<Announcement> announcements = new ArrayList<Announcement>();
        Set<String> ids = new HashSet<String>();
        for (Payload raw : payload.children("announcements")) {
            if (announcements.size() >= MAX_ANNOUNCEMENTS) {
                break;
            }
            Announcement a = announcement(raw);
            if (a != null && ids.add(a.id())) {
                announcements.add(a);
            }
        }
        String minimum = version(auto.string("minimumVersion", ""));
        return new PluginFeed(
                serial,
                auto.bool("paused", false),
                versions(auto.strings("blockedVersions")),
                versions(auto.strings("urgentVersions")),
                minimum,
                Collections.unmodifiableList(announcements));
    }

    private static Announcement announcement(Payload raw) {
        String id = raw.string("id", "");
        Announcement.Severity severity = Announcement.Severity.parse(raw.string("severity", ""));
        String title = clean(raw.string("title", ""), MAX_TITLE).replace('\n', ' ');
        String body = clean(raw.string("body", ""), MAX_BODY);
        long expires;
        try {
            expires = Instant.parse(raw.string("expiresAt", "")).toEpochMilli();
        } catch (DateTimeParseException unreadable) {
            return null;
        }
        if (!ID.matcher(id).matches() || severity == null || title.isEmpty()) {
            return null;
        }
        String link = raw.string("link", null);
        Payload targets = raw.child("targets");
        return new Announcement(id, severity, title, body,
                link != null && allowedLink(link) ? link.trim() : null,
                expires,
                version(targets.string("minVersion", "")),
                version(targets.string("maxVersion", "")),
                subset(targets.strings("platforms"), PLATFORMS),
                subset(targets.strings("roles"), ROLES));
    }

    /**
     * Whether a link may be shown. The same list as the server's, compiled in, so even a feed
     * signed by a stolen key cannot point admins at a fake download.
     */
    public static boolean allowedLink(String raw) {
        if (raw == null || raw.trim().isEmpty() || raw.trim().length() > MAX_LINK) {
            return false;
        }
        String link = raw.trim();
        for (int i = 0; i < link.length(); i++) {
            char c = link.charAt(i);
            // Printable ASCII only: no bidi overrides, no lookalike hosts, nothing a log splits on.
            if (c <= ' ' || c > '~' || c == '\\') {
                return false;
            }
        }
        URI uri;
        try {
            uri = new URI(link);
        } catch (URISyntaxException bad) {
            return false;
        }
        String rawPath = uri.getRawPath() == null ? "" : uri.getRawPath();
        // A browser resolves "/Bifrostdotgg/../evil" to "/evil", so no dot segment passes, in
        // any spelling, and nothing percent-encoded is allowed in the path either.
        if (rawPath.indexOf('%') >= 0) {
            return false;
        }
        for (String segment : rawPath.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null
                || uri.getPort() != -1 || uri.getHost() == null) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.equals("github.com")) {
            return GITHUB_PATH.matcher(rawPath.toLowerCase(Locale.ROOT)).matches();
        }
        return host.equals("heimdall.gg") || host.endsWith(".heimdall.gg")
                || host.equals("bifrost.gg") || host.endsWith(".bifrost.gg");
    }

    /**
     * Plain text only: the Minecraft section sign and every control character go, tabs become
     * spaces, and newlines are kept so a body can have lines. Then cut to {@code max}.
     */
    static String clean(String raw, int max) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), max));
        for (int i = 0; i < raw.length() && out.length() < max; i++) {
            char c = raw.charAt(i);
            if (c == '\t') {
                out.append(' ');
            } else if (c == '\n') {
                out.append('\n');
            } else if (c == '\u00a7' || Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT
                    || Character.getType(c) == Character.LINE_SEPARATOR
                    || Character.getType(c) == Character.PARAGRAPH_SEPARATOR) {
                continue;
            } else {
                out.append(c);
            }
        }
        return out.toString().trim();
    }

    private static String version(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        return trimmed.isEmpty() || trimmed.length() > 60 ? null : Versions.normalize(trimmed);
    }

    private static List<String> versions(List<String> raw) {
        List<String> out = new ArrayList<String>();
        for (String entry : raw) {
            if (out.size() >= MAX_VERSIONS) {
                break;
            }
            String v = version(entry);
            if (v != null) {
                out.add(v);
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static List<String> subset(List<String> raw, Set<String> allowed) {
        List<String> out = new ArrayList<String>();
        for (String entry : raw) {
            if (allowed.contains(entry) && !out.contains(entry)) {
                out.add(entry);
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static boolean listed(List<String> list, String version) {
        if (version == null) {
            return false;
        }
        for (String entry : list) {
            if (Versions.compare(entry, version) == 0) {
                return true;
            }
        }
        return false;
    }

    public long serial() {
        return serial;
    }

    @Override
    public boolean paused() {
        return paused;
    }

    @Override
    public boolean blocked(String version) {
        return listed(blockedVersions, version);
    }

    @Override
    public boolean urgent(String version) {
        return listed(urgentVersions, version);
    }

    /** The version servers below which get a stronger update notice, or {@code null}. */
    public String minimumVersion() {
        return minimumVersion;
    }

    public List<Announcement> announcements() {
        return announcements;
    }

    /** The unexpired announcements meant for {@code audience}, in feed order. */
    public List<Announcement> live(Audience audience, long nowMs) {
        List<Announcement> out = new ArrayList<Announcement>();
        for (Announcement a : announcements) {
            if (!a.expired(nowMs) && a.appliesTo(audience)) {
                out.add(a);
            }
        }
        return out;
    }
}
