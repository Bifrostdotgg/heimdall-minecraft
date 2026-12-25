package com.heimdall.core.update;

import com.heimdall.shell.contract.ShellContract;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The backup a proxy installer keeps before it overwrites its own running jar, and the way back
 * (departure D94).
 *
 * <p>Velocity and BungeeCord have no update folder, so their installers replace the running jar in
 * place. That used to be one-way: once the bytes were swapped there was nothing to undo with. The
 * automatic updater needs a way back, because a release whose live swap failed must not be the
 * thing the next restart loads. So the installer copies its own jar to {@link #PREVIOUS} in the data
 * folder first, and {@link #restore} puts it back.
 *
 * <p>Both directions go through a temp file and a rename, the same as the download itself, so the
 * running process keeps reading the inode it opened and a crash half-way never leaves a truncated
 * jar where the platform will look for one.
 */
public final class InPlaceJar {

    /**
     * The backup, under the plugin's data folder. In a folder of its own so it is never mistaken
     * for the data-folder fallback jar an operator is told to move into {@code plugins/}.
     */
    public static final String PREVIOUS = ShellContract.PREVIOUS_JAR;

    private InPlaceJar() {
    }

    /**
     * Copies {@code ownJar} to {@code <dataDirectory>/backup/previous.jar}, but only when the jar on
     * disk is {@code runningVersion}. A jar of another version is not what is running: a live swap or
     * a fallback core is, and the backup already holds the jar from before.
     *
     * <p>An existing backup is only ever replaced by a complete new one. When this makes none, for
     * whatever reason, the old one stays for an admin to use, and {@link #restore} checks it is the
     * running version before an automatic undo does.
     *
     * @return whether a backup was made
     */
    public static boolean backupIfRunning(Path ownJar, Path dataDirectory, String runningVersion)
            throws IOException {
        if (isAnotherVersion(ownJar, runningVersion)) {
            return false;
        }
        Path previous = dataDirectory.resolve(PREVIOUS);
        Files.createDirectories(previous.toAbsolutePath().getParent());
        replaceWithCopy(ownJar, previous);
        return true;
    }

    /** Whether a jar says it is {@code version}. One with no readable version does not. */
    private static boolean isVersion(Path jar, String version) {
        String found = jarVersion(jar);
        return found != null && Versions.normalize(found).equals(Versions.normalize(version));
    }

    /**
     * Whether a jar says it is some other version. One with no readable version does not, so it is
     * still copied: it is the jar about to be replaced, and an admin may want it back by hand.
     */
    private static boolean isAnotherVersion(Path jar, String version) {
        String found = jarVersion(jar);
        return found != null && !Versions.normalize(found).equals(Versions.normalize(version));
    }

    /** The {@code version:} in a jar's plugin.yml, or {@code null} when it cannot be read. */
    static String jarVersion(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("plugin.yml");
            if (entry == null) {
                return null;
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    zip.getInputStream(entry), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("version:")) {
                        String value = line.substring("version:".length()).trim();
                        if (value.length() >= 2 && (value.charAt(0) == '"' || value.charAt(0) == '\'')
                                && value.charAt(value.length() - 1) == value.charAt(0)) {
                            value = value.substring(1, value.length() - 1);
                        }
                        return value.isEmpty() ? null : value;
                    }
                }
                return null;
            }
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * Undoes an install that put a release at {@code target}.
     *
     * <ul>
     *   <li>{@code target} is the running jar: the backup goes back over it.
     *   <li>{@code target} is the data-folder fallback ({@code <dataDirectory>/heimdall-*.jar},
     *       written when the jar could not be replaced): it is deleted, since the running jar was
     *       never touched. Any other path is left alone and the answer is false.
     * </ul>
     *
     * @return whether the restart will load what the backup holds (or the untouched jar); false when
     *     the running jar was replaced and there is no backup that says it is
     *     {@code runningVersion} to restore
     */
    public static boolean restore(Path target, Path ownJar, Path dataDirectory, String runningVersion)
            throws IOException {
        if (target == null) {
            return false;
        }
        if (ownJar != null && sameFile(target, ownJar)) {
            Path previous = dataDirectory.resolve(PREVIOUS);
            if (!Files.isRegularFile(previous) || !isVersion(previous, runningVersion)) {
                return false;
            }
            replaceWithCopy(previous, ownJar);
            return true;
        }
        // Only ever the data-folder fallback this class's installers write. A record edited by
        // hand must not be able to name any other file for deletion.
        Path name = target.getFileName();
        Path parent = target.toAbsolutePath().normalize().getParent();
        if (name == null || parent == null
                || !parent.equals(dataDirectory.toAbsolutePath().normalize())
                || !name.toString().startsWith("heimdall-") || !name.toString().endsWith(".jar")) {
            return false;
        }
        Files.deleteIfExists(target);
        return true;
    }

    private static boolean sameFile(Path a, Path b) {
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    private static void replaceWithCopy(Path source, Path destination) throws IOException {
        Path parent = destination.toAbsolutePath().getParent();
        Path temp = Files.createTempFile(parent, destination.getFileName().toString(), ".part");
        try {
            Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
