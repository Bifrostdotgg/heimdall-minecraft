package com.heimdall.core.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
        Files.write(own, bytes("old"));
        InPlaceJar.backup(own, data);
        Files.write(own, bytes("new"));

        assertTrue(InPlaceJar.restore(own, own, data));
        assertArrayEquals(bytes("old"), Files.readAllBytes(own));
        assertTrue(Files.isRegularFile(data.resolve(InPlaceJar.PREVIOUS)));
    }

    @Test
    @DisplayName("with no backup the running jar is left alone and the answer is false")
    void noBackup() throws Exception {
        Path own = dir.resolve("heimdall.jar");
        Files.write(own, bytes("new"));
        assertFalse(InPlaceJar.restore(own, own, dir.resolve("data")));
        assertArrayEquals(bytes("new"), Files.readAllBytes(own));
    }

    @Test
    @DisplayName("a data-folder fallback is deleted, since the running jar was never touched")
    void deletesFallback() throws Exception {
        Path fallback = dir.resolve("heimdall-3.1.0.jar");
        Files.write(fallback, bytes("new"));
        assertTrue(InPlaceJar.restore(fallback, dir.resolve("heimdall.jar"), dir));
        assertFalse(Files.exists(fallback));
        assertFalse(InPlaceJar.restore(null, null, dir));
    }
}
