package com.heimdall.platform.bukkit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.heimdall.core.BuildConstants;
import com.heimdall.core.http.model.PluginRelease;
import com.heimdall.core.log.RecordingLogger;
import com.heimdall.core.testing.JarServer;
import com.heimdall.core.update.DownloadRefusedException;
import com.heimdall.core.update.InPlaceJar;
import com.heimdall.core.update.UpdateDownloader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The jar an update replaces is kept, so there is a way back from a release that will not start. */
class BukkitUpdateInstallerTest {

    private static final byte[] NEW = "PK the new release".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dir;

    private final RecordingLogger logger = new RecordingLogger(true);
    private JarServer server;
    private Path plugins;
    private Path ownJar;
    private Path previous;
    private BukkitUpdateInstaller installer;

    @BeforeEach
    void setUp() throws Exception {
        server = new JarServer(NEW);
        plugins = Files.createDirectories(dir.resolve("plugins"));
        Path dataFolder = Files.createDirectories(plugins.resolve("Heimdall"));
        ownJar = plugins.resolve("Heimdall.jar");
        previous = dataFolder.resolve(InPlaceJar.PREVIOUS);
        installer = new BukkitUpdateInstaller(logger, ownJar.toFile(), dataFolder.toFile());
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private void installedJar(String version) throws Exception {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(ownJar))) {
            zip.putNextEntry(new ZipEntry("plugin.yml"));
            zip.write(("name: Heimdall\nversion: '" + version + "'\n")
                    .getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }

    private void install(String sha256) throws Exception {
        installer.install(PluginRelease.builder().version("99.0.0")
                        .downloadUrl(server.url("/heimdall.jar")).sha256(sha256).build(),
                new UpdateDownloader(logger, JarServer.loopbackPolicy()));
    }

    @Test
    @DisplayName("staging an update keeps a copy of the running jar")
    void keepsTheRunningJar() throws Exception {
        installedJar(BuildConstants.VERSION);

        install(JarServer.sha256(NEW));

        assertArrayEquals(NEW, Files.readAllBytes(plugins.resolve("update").resolve("Heimdall.jar")));
        assertArrayEquals(Files.readAllBytes(ownJar), Files.readAllBytes(previous));
    }

    @Test
    @DisplayName("an installed jar that is not what is running does not replace the kept copy")
    void anotherVersionKeepsTheOlderCopy() throws Exception {
        installedJar("98.0.0");
        Files.createDirectories(previous.getParent());
        byte[] kept = {1, 2, 3};
        Files.write(previous, kept);

        install(JarServer.sha256(NEW));

        assertArrayEquals(kept, Files.readAllBytes(previous));
    }

    @Test
    @DisplayName("a refused download keeps nothing")
    void refusedDownload() throws Exception {
        installedJar(BuildConstants.VERSION);

        assertThrows(DownloadRefusedException.class, () -> install(JarServer.sha256(new byte[] {9})));

        assertFalse(Files.exists(previous));
    }
}
