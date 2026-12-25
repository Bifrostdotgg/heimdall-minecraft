package com.heimdall.core.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InPlaceJarTest {

    @TempDir
    Path dir;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a replaced running jar is put back from the backup")
    void restoresOwnJar() throws Exception {
        Path plugins = Files.createDirectories(dir.resolve("plugins"));
        Path data = plugins.resolve("Heimdall");
        Path own = plugins.resolve("heimdall.jar");
        pluginJar(own, "3.0.3");
        byte[] old = Files.readAllBytes(own);
        InPlaceJar.backupIfRunning(own, data, "3.0.3");
        Files.write(own, bytes("new"));

        assertTrue(InPlaceJar.restore(own, own, data, "3.0.3"));
        assertArrayEquals(old, Files.readAllBytes(own));
        assertTrue(Files.isRegularFile(data.resolve(InPlaceJar.PREVIOUS)));
    }

    @Test
    @DisplayName("a backup whose version cannot be read is never put back")
    void unreadableBackupIsNotRestored() throws Exception {
        Path own = dir.resolve("heimdall.jar");
        Path previous = dir.resolve("data").resolve(InPlaceJar.PREVIOUS);
        Files.createDirectories(previous.getParent());
        Files.write(own, bytes("new"));

        Files.write(previous, bytes("not a jar"));
        assertFalse(InPlaceJar.restore(own, own, dir.resolve("data"), "3.0.3"));
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(previous))) {
            zip.putNextEntry(new ZipEntry("plugin.yml"));
            zip.write(bytes("name: Heimdall\n"));
            zip.closeEntry();
        }
        assertFalse(InPlaceJar.restore(own, own, dir.resolve("data"), "3.0.3"));

        assertArrayEquals(bytes("new"), Files.readAllBytes(own));
        assertTrue(Files.isRegularFile(previous));
    }

    @Test
    @DisplayName("with no backup the running jar is left alone and the answer is false")
    void noBackup() throws Exception {
        Path own = dir.resolve("heimdall.jar");
        Files.write(own, bytes("new"));
        assertFalse(InPlaceJar.restore(own, own, dir.resolve("data"), "3.0.3"));
        assertArrayEquals(bytes("new"), Files.readAllBytes(own));
    }

    @Test
    @DisplayName("a data-folder fallback is deleted, since the running jar was never touched")
    void deletesFallback() throws Exception {
        Path fallback = dir.resolve("heimdall-3.1.0.jar");
        Files.write(fallback, bytes("new"));
        assertTrue(InPlaceJar.restore(fallback, dir.resolve("heimdall.jar"), dir, "3.0.3"));
        assertFalse(Files.exists(fallback));
        assertFalse(InPlaceJar.restore(null, null, dir, "3.0.3"));
    }

    @Test
    @DisplayName("a revert never deletes a file outside the data-folder fallback")
    void refusesOtherPaths() throws Exception {
        Path elsewhere = dir.resolve("config.yml");
        Files.write(elsewhere, bytes("keep"));
        assertFalse(InPlaceJar.restore(elsewhere, dir.resolve("heimdall.jar"), dir.resolve("data"), "3.0.3"));
        assertTrue(Files.exists(elsewhere));
    }

    @Test
    @DisplayName("a backup that fails leaves the older one whole")
    void failedBackupKeepsTheOldOne() throws Exception {
        Path own = dir.resolve("heimdall.jar");
        Path data = dir.resolve("data");
        Files.write(own, bytes("old"));
        InPlaceJar.backupIfRunning(own, data, "3.0.3");
        Files.delete(own);
        assertThrows(java.io.IOException.class,
                () -> InPlaceJar.backupIfRunning(own, data, "3.0.3"));
        assertArrayEquals(bytes("old"), Files.readAllBytes(data.resolve(InPlaceJar.PREVIOUS)));
    }

    private static void pluginJar(Path jar, String version) throws Exception {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("plugin.yml"));
            zip.write(bytes("name: Heimdall\nversion: '" + version + "'\nmain: x.Y\n"));
            zip.closeEntry();
        }
    }

    @Test
    @DisplayName("a jar on disk that is not the running version is never backed up")
    void onlyTheRunningVersionIsBackedUp() throws Exception {
        Path plugins = Files.createDirectories(dir.resolve("plugins"));
        Path data = plugins.resolve("Heimdall");
        Path own = plugins.resolve("heimdall.jar");
        pluginJar(own, "3.0.3");
        assertTrue(InPlaceJar.backupIfRunning(own, data, "v3.0.3"));
        assertTrue(Files.isRegularFile(data.resolve(InPlaceJar.PREVIOUS)));

        // A rolled-back swap left 3.1.0 on disk while 3.0.3 runs.
        byte[] kept = Files.readAllBytes(data.resolve(InPlaceJar.PREVIOUS));
        pluginJar(own, "3.1.0");
        assertFalse(InPlaceJar.backupIfRunning(own, data, "3.0.3"));
        assertArrayEquals(kept, Files.readAllBytes(data.resolve(InPlaceJar.PREVIOUS)));

        assertFalse(InPlaceJar.restore(own, own, data, "3.0.4"), "not what is running");
        assertTrue(InPlaceJar.restore(own, own, data, "3.0.3"));
        assertArrayEquals(kept, Files.readAllBytes(own));
    }
}
