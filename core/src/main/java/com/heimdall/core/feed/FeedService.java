package com.heimdall.core.feed;

import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.update.FleetControls;
import com.heimdall.core.update.Versions;
import com.heimdall.core.util.AtomicFiles;
import com.heimdall.core.util.Registration;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

/**
 * Keeps the last verified feed, polls for a newer one, and decides which admin is told what
 * (departure D94).
 *
 * <h2>What is trusted</h2>
 *
 * <p>Only a feed whose signature verifies against {@link FeedKeys}, and only if its serial is
 * higher than any this server has accepted. The serial check is what stops a replay: an old,
 * validly signed feed (one with an update pause since lifted, say) cannot be served again to undo a
 * newer one. A failed fetch, a bad signature or a lower serial leaves the last good feed in force.
 *
 * <h2>Who is told</h2>
 *
 * <ul>
 *   <li>The console gets one line per new announcement.
 *   <li>Online admins are told a new announcement once; an admin who joins is told each live one
 *       they have not seen, remembered per admin in the data folder.
 *   <li>{@code critical} repeats on every admin join until it expires or the admin dismisses it.
 * </ul>
 *
 * <p>Everything is plain text: titles and bodies are rendered with {@link Component#text}, never
 * parsed for formatting, and links are shown as text with no click action.
 *
 * <p>{@code announcementsEnabled: false} in {@code bootstrap.yml} turns all of it off, the fleet
 * switches included: no fetch is made, nothing is shown, and {@link #controls()} answers
 * {@link FleetControls#NONE}.
 */
public final class FeedService {

    public static final String ENVELOPE_FILE = "feed.json";
    public static final String STATE_FILE = "feed-state.properties";
    static final long FIRST_POLL_MIN_MS = TimeUnit.SECONDS.toMillis(10);
    static final long FIRST_POLL_JITTER_MS = TimeUnit.SECONDS.toMillis(50);
    static final long POLL_INTERVAL_MS = TimeUnit.HOURS.toMillis(6);
    static final long POLL_JITTER_MS = TimeUnit.MINUTES.toMillis(30);

    /** An online player who holds {@code heimdall.admin}. */
    public interface Recipient {
        UUID uuid();

        void send(Component line);
    }

    /** Who is online and may be told. Never throws; answers empty when it cannot tell. */
    public interface Admins {
        Collection<Recipient> online();
    }

    private final HeimdallLogger logger;
    private final Path dataDir;
    private final FeedFetcher fetcher;
    private final Map<String, PublicKey> keys;
    private final Supplier<Audience> audience;
    private final BooleanSupplier enabled;
    private final LongSupplier clock;
    private final Admins admins;
    private final Supplier<String> commandLabel;
    private final Random random;

    private final Object lock = new Object();
    /** Set when this generation's poll is closed; a fetch still in flight then changes nothing. */
    private volatile boolean closed;
    /** The last rejection reported at WARN, so the same one is not repeated every poll. */
    private String lastRejection;
    private PluginFeed current;
    private String etag;
    private long highestSerial;
    private long lastCheckMs;
    private String lastProblem;
    private final Set<String> announced = new LinkedHashSet<String>();
    private final Map<String, Set<String>> seen = new HashMap<String, Set<String>>();
    private final Map<String, Set<String>> dismissed = new HashMap<String, Set<String>>();

    public FeedService(HeimdallLogger logger, Path dataDir, FeedFetcher fetcher,
            Map<String, PublicKey> keys, Supplier<Audience> audience, BooleanSupplier enabled,
            LongSupplier clock, Admins admins, Supplier<String> commandLabel, Random random) {
        this.logger = logger;
        this.dataDir = dataDir;
        this.fetcher = fetcher;
        this.keys = keys;
        this.audience = audience;
        this.enabled = enabled;
        this.clock = clock;
        this.admins = admins;
        this.commandLabel = commandLabel;
        this.random = random;
    }

    // ── Persistence ──────────────────────────────────────────────────────────

    /**
     * Reads the last verified feed and the per-admin memory back. The stored envelope is verified
     * again, so a file edited by hand is ignored like any other unsigned feed.
     */
    public void loadAtStart() {
        synchronized (lock) {
            Properties props = new Properties();
            Path stateFile = dataDir.resolve(STATE_FILE);
            if (Files.isRegularFile(stateFile)) {
                try (InputStream in = Files.newInputStream(stateFile)) {
                    props.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
                } catch (IOException | IllegalArgumentException unreadable) {
                    logger.warn("could not read " + stateFile + ": " + unreadable.getMessage());
                }
            }
            etag = blankToNull(props.getProperty("etag"));
            highestSerial = parseLong(props.getProperty("serial"));
            lastCheckMs = parseLong(props.getProperty("lastCheckMs"));
            announced.addAll(split(props.getProperty("announced")));
            for (String name : props.stringPropertyNames()) {
                if (name.startsWith("seen.")) {
                    seen.put(name.substring(5), new LinkedHashSet<String>(split(props.getProperty(name))));
                } else if (name.startsWith("dismissed.")) {
                    dismissed.put(name.substring(10),
                            new LinkedHashSet<String>(split(props.getProperty(name))));
                }
            }
            Path envelopeFile = dataDir.resolve(ENVELOPE_FILE);
            if (!Files.isRegularFile(envelopeFile)) {
                return;
            }
            try {
                byte[] bytes = Files.readAllBytes(envelopeFile);
                PluginFeed feed = PluginFeed.parse(SignedFeed.open(
                        new String(bytes, StandardCharsets.UTF_8), keys));
                if (feed.serial() < highestSerial) {
                    // Older than one this server already accepted: a lost write or a swapped file.
                    throw new FeedRejectedException("it is older than serial " + highestSerial);
                }
                current = feed;
                highestSerial = feed.serial();
            } catch (IOException | FeedRejectedException unusable) {
                // Without a trusted copy the ETag would make the server answer 304 forever.
                etag = null;
                logger.debug(() -> "the stored announcement feed is not usable: " + unusable.getMessage());
            }
        }
    }

    private void saveState() {
        if (closed) {
            // Swapped out: the next core owns feed-state.properties now. Always called under lock,
            // which is where closed is set.
            return;
        }
        Properties props = new Properties();
        if (etag != null) {
            props.setProperty("etag", etag);
        }
        props.setProperty("serial", Long.toString(highestSerial));
        props.setProperty("lastCheckMs", Long.toString(lastCheckMs));
        props.setProperty("announced", String.join(",", announced));
        for (Map.Entry<String, Set<String>> entry : new TreeMap<String, Set<String>>(seen).entrySet()) {
            props.setProperty("seen." + entry.getKey(), String.join(",", entry.getValue()));
        }
        for (Map.Entry<String, Set<String>> entry : new TreeMap<String, Set<String>>(dismissed).entrySet()) {
            props.setProperty("dismissed." + entry.getKey(), String.join(",", entry.getValue()));
        }
        try {
            StringWriter out = new StringWriter();
            props.store(out, "Heimdall announcement feed state (departure D94)");
            AtomicFiles.writeUtf8(dataDir.resolve(STATE_FILE), out.toString());
        } catch (IOException notSaved) {
            logger.warn("could not save " + STATE_FILE + ": " + notSaved.getMessage());
        }
    }

    // ── Polling ──────────────────────────────────────────────────────────────

    /** Polls shortly after start, then every six hours, each with a random offset. */
    public Registration start(final ScheduledExecutorService scheduler, final Executor io) {
        final Object handleLock = new Object();
        final ScheduledFuture<?>[] handle = new ScheduledFuture<?>[1];
        final boolean[] closed = new boolean[1];
        final Runnable[] tick = new Runnable[1];
        tick[0] = new Runnable() {
            @Override
            public void run() {
                try {
                    io.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                poll();
                            } catch (RuntimeException broken) {
                                logger.error("the announcement feed check failed", broken);
                            }
                        }
                    });
                } catch (RejectedExecutionException shuttingDown) {
                    return;
                }
                schedule(scheduler, handleLock, handle, closed, tick[0],
                        POLL_INTERVAL_MS + jitter(POLL_JITTER_MS));
            }
        };
        schedule(scheduler, handleLock, handle, closed, tick[0],
                FIRST_POLL_MIN_MS + jitter(FIRST_POLL_JITTER_MS));
        return Registration.once(new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    FeedService.this.closed = true;
                }
                synchronized (handleLock) {
                    closed[0] = true;
                    if (handle[0] != null) {
                        handle[0].cancel(false);
                    }
                }
            }
        });
    }

    private static void schedule(ScheduledExecutorService scheduler, Object handleLock,
            ScheduledFuture<?>[] handle, boolean[] closed, Runnable tick, long delayMs) {
        synchronized (handleLock) {
            if (closed[0]) {
                return;
            }
            try {
                handle[0] = scheduler.schedule(tick, delayMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException shuttingDown) {
                closed[0] = true;
            }
        }
    }

    private long jitter(long bound) {
        synchronized (random) {
            return (long) (random.nextDouble() * bound);
        }
    }

    /** One fetch. Blocks for up to the fetch timeout; call it on an io thread. */
    public void poll() {
        if (!enabled.getAsBoolean()) {
            return;
        }
        String held;
        synchronized (lock) {
            held = current == null ? null : etag;
        }
        FeedFetcher.Result result;
        try {
            result = fetcher.fetch(held);
        } catch (IOException | RuntimeException failed) {
            synchronized (lock) {
                boolean first = lastProblem == null;
                lastProblem = "could not reach the feed: " + failed.getMessage();
                if (first) {
                    logger.info("announcement feed: " + lastProblem + " (keeping the last copy)");
                } else {
                    logger.debug(() -> "announcement feed: " + failed.getMessage());
                }
            }
            return;
        }
        List<Announcement> fresh = null;
        synchronized (lock) {
            if (closed) {
                // A newer core owns the files now; this answer is for nobody.
                return;
            }
            lastCheckMs = clock.getAsLong();
            lastProblem = null;
            if (result.kind() == FeedFetcher.Result.Kind.BODY) {
                fresh = accept(result);
            }
            saveState();
        }
        if (fresh != null && !fresh.isEmpty()) {
            announce(fresh);
        }
    }

    /** Takes a fetched body under the lock; answers the announcements nobody was told about yet. */
    private List<Announcement> accept(FeedFetcher.Result result) {
        PluginFeed feed;
        try {
            feed = PluginFeed.parse(SignedFeed.open(result.body(), keys));
        } catch (FeedRejectedException rejected) {
            lastProblem = "ignored a feed: " + rejected.getMessage();
            if (!lastProblem.equals(lastRejection)) {
                lastRejection = lastProblem;
                logger.warn("announcement feed: " + lastProblem);
            } else {
                logger.debug(() -> "announcement feed: " + rejected.getMessage());
            }
            return null;
        }
        if (current != null && feed.serial() == current.serial()) {
            etag = result.etag();
            return null;
        }
        // Equal to the highest is accepted only with no copy held (the stored envelope was lost).
        if (feed.serial() < highestSerial || (current != null && feed.serial() < current.serial())) {
            lastProblem = "ignored a feed with serial " + feed.serial()
                    + ", older than " + highestSerial + " (a replay, or a reset on the server)";
            if (!lastProblem.equals(lastRejection)) {
                lastRejection = lastProblem;
                logger.warn("announcement feed: " + lastProblem);
            }
            return null;
        }
        try {
            AtomicFiles.writeUtf8(dataDir.resolve(ENVELOPE_FILE), result.body());
        } catch (IOException notSaved) {
            logger.warn("could not save " + ENVELOPE_FILE + ": " + notSaved.getMessage());
        }
        current = feed;
        etag = result.etag();
        highestSerial = feed.serial();
        lastRejection = null;
        prune();
        List<Announcement> fresh = new ArrayList<Announcement>();
        for (Announcement a : feed.live(audience.get(), clock.getAsLong())) {
            if (announced.add(a.id())) {
                fresh.add(a);
            }
        }
        return fresh;
    }

    /** Forgets ids the feed no longer carries, so the state file stays bounded. */
    private void prune() {
        Set<String> ids = new HashSet<String>();
        for (Announcement a : current.announcements()) {
            ids.add(a.id());
        }
        announced.retainAll(ids);
        for (Map<String, Set<String>> perAdmin : Arrays.asList(seen, dismissed)) {
            Iterator<Map.Entry<String, Set<String>>> it = perAdmin.entrySet().iterator();
            while (it.hasNext()) {
                Set<String> set = it.next().getValue();
                set.retainAll(ids);
                if (set.isEmpty()) {
                    it.remove();
                }
            }
        }
    }

    /** Tells the console and every online admin about announcements that just arrived. */
    private void announce(List<Announcement> fresh) {
        if (closed) {
            return;
        }
        for (Announcement a : fresh) {
            logger.info("Heimdall announcement (" + a.severity().name().toLowerCase(Locale.ROOT) + "): "
                    + a.title() + (a.body().isEmpty() ? "" : ". " + a.body().replace('\n', ' '))
                    + (a.link() == null ? "" : " " + a.link()));
        }
        Collection<Recipient> online;
        try {
            online = admins.online();
        } catch (RuntimeException unavailable) {
            return;
        }
        for (Recipient admin : online) {
            List<Component> lines = new ArrayList<Component>();
            synchronized (lock) {
                if (closed) {
                    // Swapped out mid-loop: the next core owns feed-state.properties now.
                    return;
                }
                Set<String> mine = setFor(seen, admin.uuid());
                for (Announcement a : fresh) {
                    if (mine.add(a.id())) {
                        lines.addAll(render(a));
                    }
                }
                saveState();
            }
            send(admin, lines);
        }
    }

    private void send(Recipient admin, List<Component> lines) {
        try {
            for (Component line : lines) {
                admin.send(line);
            }
        } catch (RuntimeException gone) {
            logger.debug(() -> "could not tell " + admin.uuid() + " about an announcement: " + gone);
        }
    }

    // ── What admins see ──────────────────────────────────────────────────────

    /** The fleet switches the automatic updater obeys; {@link FleetControls#NONE} without a feed. */
    public FleetControls controls() {
        if (!enabled.getAsBoolean()) {
            return FleetControls.NONE;
        }
        synchronized (lock) {
            return current == null ? FleetControls.NONE : current;
        }
    }

    /** What an admin who just joined is told, marking it seen. Empty when there is nothing. */
    public List<Component> joinLines(UUID admin) {
        if (!enabled.getAsBoolean()) {
            return Collections.emptyList();
        }
        List<Component> lines = new ArrayList<Component>();
        synchronized (lock) {
            if (current == null) {
                return lines;
            }
            String notice = versionNotice();
            if (notice != null) {
                lines.add(Component.text("[Heimdall] " + notice, NamedTextColor.RED));
            }
            Set<String> mine = setFor(seen, admin);
            Set<String> gone = setFor(dismissed, admin);
            boolean changed = false;
            for (Announcement a : current.live(audience.get(), clock.getAsLong())) {
                boolean repeat = a.severity() == Announcement.Severity.CRITICAL && !gone.contains(a.id());
                if (mine.add(a.id())) {
                    changed = true;
                    lines.addAll(render(a));
                } else if (repeat) {
                    lines.addAll(render(a));
                }
            }
            if (mine.isEmpty()) {
                seen.remove(admin.toString());
            }
            if (gone.isEmpty()) {
                dismissed.remove(admin.toString());
            }
            if (changed) {
                saveState();
            }
        }
        return lines;
    }

    /** The {@code /hd news} listing. */
    public List<Component> newsLines() {
        List<Component> lines = new ArrayList<Component>();
        if (!enabled.getAsBoolean()) {
            lines.add(Component.text("The announcement feed is off (announcementsEnabled: false in "
                    + "bootstrap.yml).", NamedTextColor.GRAY));
            return lines;
        }
        synchronized (lock) {
            if (current == null) {
                lines.add(Component.text(lastProblem == null
                        ? "No announcements have been received yet."
                        : "No announcements yet: " + lastProblem + ".", NamedTextColor.GRAY));
                return lines;
            }
            String notice = versionNotice();
            if (notice != null) {
                lines.add(Component.text(notice, NamedTextColor.RED));
            }
            List<Announcement> live = current.live(audience.get(), clock.getAsLong());
            if (live.isEmpty()) {
                lines.add(Component.text("No announcements for this server right now.", NamedTextColor.GRAY));
            }
            for (Announcement a : live) {
                lines.addAll(render(a));
                lines.add(Component.text("  id " + a.id() + ", until " + date(a.expiresAtMs()),
                        NamedTextColor.DARK_GRAY));
            }
            if (lastProblem != null) {
                lines.add(Component.text("Last check: " + lastProblem + ".", NamedTextColor.DARK_GRAY));
            }
        }
        return lines;
    }

    /**
     * Stops a {@code critical} announcement repeating for this admin.
     *
     * @return {@code false} when no live announcement has that id
     */
    public boolean dismiss(UUID admin, String id) {
        synchronized (lock) {
            if (current == null) {
                return false;
            }
            for (Announcement a : current.live(audience.get(), clock.getAsLong())) {
                if (a.id().equals(id)) {
                    setFor(dismissed, admin).add(id);
                    setFor(seen, admin).add(id);
                    saveState();
                    return true;
                }
            }
            return false;
        }
    }

    /** A stronger update notice when this version is blocked or below the minimum, else null. */
    private String versionNotice() {
        String running = audience.get().version();
        String update = "Update with /" + commandLabel.get() + " update.";
        if (current.blocked(running)) {
            return "Heimdall " + running + " has a known problem. " + update;
        }
        String minimum = current.minimumVersion();
        if (minimum != null && Versions.compare(running, minimum) < 0) {
            return "Heimdall " + running + " is older than " + minimum
                    + ", the oldest version Bifrost supports. " + update;
        }
        return null;
    }

    private List<Component> render(Announcement a) {
        List<Component> out = new ArrayList<Component>();
        NamedTextColor colour;
        String label;
        switch (a.severity()) {
            case CRITICAL:
                colour = NamedTextColor.RED;
                label = "Important";
                break;
            case WARNING:
                colour = NamedTextColor.GOLD;
                label = "Warning";
                break;
            default:
                colour = NamedTextColor.AQUA;
                label = "News";
                break;
        }
        out.add(Component.text("[Heimdall " + label + "] ", colour)
                .append(Component.text(a.title(), NamedTextColor.WHITE)));
        for (String line : a.body().split("\n")) {
            if (!line.trim().isEmpty()) {
                out.add(Component.text(line, NamedTextColor.GRAY));
            }
        }
        if (a.link() != null) {
            out.add(Component.text(a.link(), NamedTextColor.AQUA));
        }
        if (a.severity() == Announcement.Severity.CRITICAL) {
            out.add(Component.text("Hide it with /" + commandLabel.get() + " news dismiss " + a.id(),
                    NamedTextColor.DARK_GRAY));
        }
        return out;
    }

    /** The current feed's serial, or 0; for status output and tests. */
    public long serial() {
        synchronized (lock) {
            return current == null ? 0 : current.serial();
        }
    }

    private static Set<String> setFor(Map<String, Set<String>> map, UUID admin) {
        String key = admin.toString();
        Set<String> set = map.get(key);
        if (set == null) {
            set = new LinkedHashSet<String>();
            map.put(key, set);
        }
        return set;
    }

    private static String date(long ms) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(ms));
    }

    private static List<String> split(String raw) {
        List<String> out = new ArrayList<String>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split(",")) {
            if (!part.trim().isEmpty()) {
                out.add(part.trim());
            }
        }
        return out;
    }

    private static long parseLong(String raw) {
        try {
            return raw == null ? 0 : Long.parseLong(raw.trim());
        } catch (NumberFormatException bad) {
            return 0;
        }
    }

    private static String blankToNull(String raw) {
        return raw == null || raw.trim().isEmpty() ? null : raw.trim();
    }
}
