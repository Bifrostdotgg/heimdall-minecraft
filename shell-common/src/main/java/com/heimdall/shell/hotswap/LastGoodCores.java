package com.heimdall.shell.hotswap;

import com.heimdall.shell.contract.CoreIdentity;
import com.heimdall.shell.contract.ShellContract;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/**
 * Remembers, on disk, which cores have actually started on this server, so a boot whose installed
 * core cannot run has something to fall back to.
 *
 * <p>Up to {@link #MAX} cores, newest first. After a successful boot there is one: the installed
 * core. A live swap puts its core in front and keeps the one before it, because the swapped-in core
 * is usually the one the next boot loads, and it is no use as its own fallback.
 *
 * <p>Only a core that started is ever recorded. A core that is merely in the folder (staged and
 * never run, or rolled back) is not a candidate. Each entry carries the file's SHA-256, and a file
 * that no longer matches it is not offered.
 *
 * <p>Not thread-safe; {@link ShellHost} only uses it while it holds its transition lock.
 */
final class LastGoodCores {

    /** The record, next to the cores it names. */
    static final String FILE = "last-good.properties";

    /** How many cores are remembered. */
    static final int MAX = 2;

    private static final String KEY_FILE = "file.";
    private static final String KEY_SHA256 = "sha256.";

    private final Path coreDir;
    private final ShellLog log;

    LastGoodCores(Path coreDir, ShellLog log) {
        this.coreDir = coreDir;
        this.log = log;
    }

    /** One recorded core: its file name and the hash that file had when it started. */
    private static final class Entry {

        final String file;
        final String sha256;

        Entry(String file, String sha256) {
            this.file = file;
            this.sha256 = sha256;
        }
    }

    /**
     * Records that the core at {@code jar} started at boot, and removes every other core from the
     * folder. If the record cannot be written nothing is removed, so an older record keeps naming
     * files that exist.
     */
    void booted(Path jar, CoreIdentity identity) {
        if (write(Collections.singletonList(entry(jar, identity)))) {
            Set<Path> keep = new HashSet<Path>();
            keep.add(jar.toAbsolutePath().normalize());
            CoreArchive.prune(coreDir, keep, log);
        }
    }

    /** Records that the core at {@code jar} started in a live swap, ahead of the ones before it. */
    void started(Path jar, CoreIdentity identity) {
        List<Entry> entries = new ArrayList<Entry>();
        entries.add(entry(jar, identity));
        for (Entry earlier : read()) {
            if (entries.size() < MAX && !earlier.sha256.equals(identity.sha256())) {
                entries.add(earlier);
            }
        }
        write(entries);
    }

    /**
     * The recorded cores that can still be run by this shell, newest first: the file is there, is
     * the file that was recorded, and was built for this shell's contract.
     */
    List<CoreArchive.CoreJar> candidates() {
        List<CoreArchive.CoreJar> usable = new ArrayList<CoreArchive.CoreJar>();
        for (Entry entry : read()) {
            CoreArchive.CoreJar jar;
            try {
                jar = CoreArchive.describe(coreDir.resolve(entry.file));
            } catch (CoreArchiveException gone) {
                log.warn("the previous core " + entry.file + " cannot be used: " + gone.getMessage());
                continue;
            } catch (RuntimeException notAPath) {
                // A damaged record can name something this file system has no path for (a NUL, or a
                // colon on Windows). The start that asked must go on to the next one.
                log.warn("a recorded previous core cannot be used: " + notAPath);
                continue;
            }
            if (!jar.identity().sha256().equals(entry.sha256)) {
                log.warn("the previous core " + entry.file + " cannot be used: it changed since it "
                        + "last ran");
            } else if (jar.contract() != ShellContract.VERSION) {
                log.warn("the previous core " + jar.identity() + " cannot be used: it was built for "
                        + "shell contract " + jar.contract() + " and this shell implements "
                        + ShellContract.VERSION);
            } else {
                usable.add(jar);
            }
        }
        return usable;
    }

    private static Entry entry(Path jar, CoreIdentity identity) {
        return new Entry(jar.getFileName().toString(), identity.sha256());
    }

    private List<Entry> read() {
        Path record = coreDir.resolve(FILE);
        List<Entry> entries = new ArrayList<Entry>();
        if (!Files.isRegularFile(record)) {
            return entries;
        }
        Properties props = new Properties();
        try {
            Reader in = Files.newBufferedReader(record, StandardCharsets.UTF_8);
            try {
                props.load(in);
            } finally {
                in.close();
            }
        } catch (IOException | RuntimeException unreadable) {
            log.warn("could not read " + record + ": " + unreadable);
            return entries;
        }
        for (int i = 0; i < MAX; i++) {
            String file = props.getProperty(KEY_FILE + i, "").trim();
            String sha256 = props.getProperty(KEY_SHA256 + i, "").trim();
            // A name this class wrote is always a plain core file name; anything else is not ours.
            if (CoreArchive.isCoreFileName(file) && Sha256.isWellFormed(sha256)) {
                entries.add(new Entry(file, sha256));
            }
        }
        return entries;
    }

    private boolean write(List<Entry> entries) {
        Properties props = new Properties();
        for (int i = 0; i < entries.size(); i++) {
            props.setProperty(KEY_FILE + i, entries.get(i).file);
            props.setProperty(KEY_SHA256 + i, entries.get(i).sha256);
        }
        Path record = coreDir.resolve(FILE);
        Path part = coreDir.resolve(FILE + ".part");
        try {
            Writer out = Files.newBufferedWriter(part, StandardCharsets.UTF_8);
            try {
                props.store(out, "Cores that started on this server: written by the plugin, not a "
                        + "setting");
            } finally {
                out.close();
            }
            CoreArchive.moveIntoPlace(part, record);
            return true;
        } catch (IOException unwritable) {
            log.warn("could not write " + record + ", so a core that fails at the next start may "
                    + "have nothing to fall back to: " + unwritable);
            return false;
        }
    }
}
