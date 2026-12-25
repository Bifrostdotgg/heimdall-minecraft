package com.heimdall.core.update;

import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.util.AtomicFiles;
import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;

/**
 * What the automatic updater has to remember across a swap or a restart (departure D94).
 *
 * <h2>Why on disk</h2>
 *
 * <p>A live swap replaces the core this code runs in. Whoever learns how the swap went is a
 * <em>different</em> core: the new one when it starts, or the old one started again from its jar
 * after a rollback. Neither shares memory with the core that asked, so the question "did my swap to
 * 3.1.2 work?" can only be answered by writing down that it was asked, before asking, and reading it
 * back at the next start. The same file carries the versions that already failed, so no core tries
 * them again, and when the last opt-in reminder went out, so a swap or restart does not reset the
 * weekly pace.
 *
 * <p>A file the plugin writes for itself, in its data folder, next to the core cache. Not
 * {@code bootstrap.yml}: nothing here is a setting.
 *
 * <p><strong>Thread-safe.</strong> Every method is synchronized; reads go to disk so two cores never
 * disagree about what is in it.
 */
public final class AutoUpdateState {

    /** The file name, under the plugin's data folder. */
    public static final String FILE = "auto-update.properties";

    private static final String ATTEMPT_VERSION = "attemptVersion";
    private static final String ATTEMPT_FROM = "attemptFrom";
    private static final String ATTEMPT_TARGET = "attemptTarget";
    private static final String FAILED = "failedVersions";
    private static final String LAST_REMINDER = "lastReminderMs";

    /** How many failed versions are kept; the oldest go first. Bounds the file. */
    static final int MAX_FAILED = 20;

    private final HeimdallLogger logger;
    private final Path file;

    public AutoUpdateState(HeimdallLogger logger, Path file) {
        if (logger == null || file == null) {
            throw new IllegalArgumentException("logger and file are required");
        }
        this.logger = logger;
        this.file = file;
    }

    /** A live swap that was requested and not yet seen to finish, or {@code null}. */
    public synchronized Attempt attempt() {
        Properties props = read();
        String version = props.getProperty(ATTEMPT_VERSION, "").trim();
        if (version.isEmpty()) {
            return null;
        }
        return new Attempt(version, props.getProperty(ATTEMPT_FROM, "").trim(),
                props.getProperty(ATTEMPT_TARGET, "").trim());
    }

    /**
     * Records a live swap about to be requested.
     *
     * @throws IOException if it could not be written; the caller must then not request the swap,
     *     since nothing would be able to tell afterwards whether it worked
     */
    public synchronized void beginAttempt(String version, String from, Path target) throws IOException {
        Properties props = read();
        props.setProperty(ATTEMPT_VERSION, Versions.normalize(version));
        props.setProperty(ATTEMPT_FROM, Versions.normalize(from));
        props.setProperty(ATTEMPT_TARGET, target == null ? "" : target.toString());
        write(props);
    }

    /** Forgets the attempt: it finished, or it was never started. */
    public synchronized void clearAttempt() {
        Properties props = read();
        if (props.remove(ATTEMPT_VERSION) == null) {
            return;
        }
        props.remove(ATTEMPT_FROM);
        props.remove(ATTEMPT_TARGET);
        writeQuietly(props);
    }

    /**
     * {@link #clearAttempt()}, but only while the record still names {@code version}, so one swap
     * cannot erase the record of another.
     */
    public synchronized void clearAttempt(String version) {
        String held = read().getProperty(ATTEMPT_VERSION);
        if (held != null && held.equals(Versions.normalize(version))) {
            clearAttempt();
        }
    }

    /** Versions that failed to start here; never installed automatically again. */
    public synchronized Set<String> failedVersions() {
        return Collections.unmodifiableSet(parseList(read().getProperty(FAILED, "")));
    }

    /** Whether {@code version} failed before. */
    public synchronized boolean hasFailed(String version) {
        return parseList(read().getProperty(FAILED, "")).contains(Versions.normalize(version));
    }

    /** Remembers that {@code version} failed, and forgets the attempt in the same write. */
    public synchronized void markFailed(String version) {
        Properties props = read();
        Set<String> failed = parseList(props.getProperty(FAILED, ""));
        failed.add(Versions.normalize(version));
        while (failed.size() > MAX_FAILED) {
            failed.remove(failed.iterator().next());
        }
        props.setProperty(FAILED, String.join(",", failed));
        props.remove(ATTEMPT_VERSION);
        props.remove(ATTEMPT_FROM);
        props.remove(ATTEMPT_TARGET);
        writeQuietly(props);
    }

    /** When the last opt-in reminder went to a joining admin, or 0. */
    public synchronized long lastReminderMs() {
        try {
            return Long.parseLong(read().getProperty(LAST_REMINDER, "0").trim());
        } catch (NumberFormatException garbage) {
            return 0L;
        }
    }

    public synchronized void setLastReminderMs(long when) {
        Properties props = read();
        props.setProperty(LAST_REMINDER, Long.toString(when));
        writeQuietly(props);
    }

    private Properties read() {
        Properties props = new Properties();
        if (!Files.isRegularFile(file)) {
            return props;
        }
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(in);
        } catch (IOException | RuntimeException unreadable) {
            // A half-written or hand-mangled file. Starting from nothing loses a reminder time and
            // maybe a failed version; failing the updater over it would lose the updater.
            logger.warn("could not read " + file + ", starting the auto-update record afresh: "
                    + unreadable.getMessage());
        }
        return props;
    }

    private void write(Properties props) throws IOException {
        StringWriter out = new StringWriter();
        props.store(out, "Heimdall automatic updates: written by the plugin, not a setting");
        AtomicFiles.writeUtf8(file, out.toString());
    }

    private void writeQuietly(Properties props) {
        try {
            write(props);
        } catch (IOException notWritten) {
            logger.warn("could not write " + file + ": " + notWritten.getMessage());
        }
    }

    private static Set<String> parseList(String raw) {
        Set<String> out = new LinkedHashSet<String>();
        for (String part : raw.split(",")) {
            if (!part.trim().isEmpty()) {
                out.add(part.trim());
            }
        }
        return out;
    }

    /** A recorded live swap. */
    public static final class Attempt {

        private final String version;
        private final String from;
        private final String target;

        Attempt(String version, String from, String target) {
            this.version = version;
            this.from = from;
            this.target = target;
        }

        /** The version the swap went to. */
        public String version() {
            return version;
        }

        /** The version that asked for it. */
        public String from() {
            return from;
        }

        /** Where the release was installed for the restart, or {@code ""}. */
        public String target() {
            return target;
        }
    }
}
