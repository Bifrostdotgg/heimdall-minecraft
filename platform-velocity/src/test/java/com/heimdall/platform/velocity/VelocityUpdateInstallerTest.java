package com.heimdall.platform.velocity;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.BuildConstants;
import com.heimdall.core.http.model.PluginRelease;
import com.heimdall.core.log.LogLevel;
import com.heimdall.core.log.RecordingLogger;
import com.heimdall.core.testing.JarServer;
import com.heimdall.core.update.DownloadPolicy;
import com.heimdall.core.update.DownloadRefusedException;
import com.heimdall.core.update.InPlaceJar;
import com.heimdall.core.update.InstallOutcome;
import com.heimdall.core.update.UpdateDownloader;
import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.plugin.PluginDescription;
import com.velocitypowered.api.plugin.PluginManager;
import com.velocitypowered.api.proxy.ProxyServer;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The data-directory fallback is for a jar that could not be replaced, never for a download that
 * was refused (departure D87). The same four cases as the BungeeCord installer's test.
 */
class VelocityUpdateInstallerTest {

    private static final byte[] JAR = "PK the new release".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dir;

    /** The running release. */
    private byte[] old;

    private final RecordingLogger logger = new RecordingLogger(true);
    private JarServer server;
    private Path ownJar;
    private Path dataDirectory;
    private VelocityUpdateInstaller installer;

    /** An interface stand-in answering {@code method} with {@code value}, and defaults otherwise. */
    private static <T> T stub(Class<T> type, final String method, final Object value) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, called, args) -> {
                    if (called.getName().equals(method)) {
                        return value;
                    }
                    if (called.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (called.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    if (called.getReturnType() == Optional.class) {
                        return Optional.empty();
                    }
                    return null;
                }));
    }

    @BeforeEach
    void setUp() throws Exception {
        server = new JarServer(JAR);
        Path plugins = Files.createDirectories(dir.resolve("plugins"));
        old = jarOf(BuildConstants.VERSION);
        ownJar = Files.write(plugins.resolve("Heimdall.jar"), old);
        dataDirectory = Files.createDirectories(plugins.resolve("heimdall"));
        PluginDescription description =
                stub(PluginDescription.class, "getSource", Optional.of(ownJar));
        PluginContainer container = stub(PluginContainer.class, "getDescription", description);
        PluginManager manager = stub(PluginManager.class, "fromInstance", Optional.of(container));
        ProxyServer proxy = stub(ProxyServer.class, "getPluginManager", manager);
        installer = new VelocityUpdateInstaller(logger, proxy, new Object(), dataDirectory);
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private PluginRelease release(String url, String sha256) {
        return PluginRelease.builder().version("3.1.0").downloadUrl(url).sha256(sha256).build();
    }

    private long jarsInDataDirectory() throws Exception {
        try (Stream<Path> files = Files.list(dataDirectory)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".jar")).count();
        }
    }

    @Test
    @DisplayName("a checksum mismatch is refused once, not retried into the data directory")
    void mismatchIsNotRetried() throws Exception {
        UpdateDownloader downloader = new UpdateDownloader(logger, JarServer.loopbackPolicy());
        String wrong = JarServer.sha256("something else".getBytes(StandardCharsets.UTF_8));

        assertThrows(DownloadRefusedException.class, () -> installer.install(
                release(server.url("/heimdall.jar"), wrong), downloader));

        assertEquals(1, server.requests(), "the refused bytes were fetched again");
        assertEquals(0, jarsInDataDirectory());
        assertArrayEquals(old, Files.readAllBytes(ownJar));
        assertFalse(logger.logged(LogLevel.WARN, "falling back"), logger.records().toString());
    }

    @Test
    @DisplayName("a malformed checksum is refused without any fetch, and without the fallback")
    void malformedHashIsNotRetried() throws Exception {
        UpdateDownloader downloader = new UpdateDownloader(logger, JarServer.loopbackPolicy());

        assertThrows(DownloadRefusedException.class, () -> installer.install(
                release(server.url("/heimdall.jar"), "sha256:not-hex"), downloader));

        assertEquals(0, server.requests());
        assertEquals(0, jarsInDataDirectory());
    }

    @Test
    @DisplayName("a URL outside the pinned repository is refused, and not retried")
    void untrustedUrlIsNotRetried() throws Exception {
        UpdateDownloader downloader = new UpdateDownloader(logger, DownloadPolicy.github());

        assertThrows(DownloadRefusedException.class, () -> installer.install(
                release("https://example.com/heimdall.jar", null), downloader));

        assertEquals(0, jarsInDataDirectory());
        assertArrayEquals(old, Files.readAllBytes(ownJar));
    }

    @Test
    @DisplayName("a jar that really cannot be replaced still falls back to the data directory")
    void lockedJarFallsBack() throws Exception {
        // A directory where the .part file would go: the write fails the way a locked or
        // read-only plugins directory does, with an ordinary IOException.
        Files.createDirectories(ownJar.resolveSibling("Heimdall.jar.part"));
        Files.write(ownJar.resolveSibling("Heimdall.jar.part").resolve("keep"), old);
        UpdateDownloader downloader = new UpdateDownloader(logger, JarServer.loopbackPolicy());

        InstallOutcome outcome = installer.install(
                release(server.url("/heimdall.jar"), JarServer.sha256(JAR)), downloader);

        assertTrue(outcome.installed(), outcome.message());
        assertEquals(dataDirectory.resolve("heimdall-3.1.0.jar"), outcome.target());
        assertArrayEquals(JAR, Files.readAllBytes(outcome.target()));
        assertTrue(logger.logged(LogLevel.WARN, "falling back"), logger.records().toString());
    }

    @Test
    @DisplayName("a later install, even a refused one, keeps the backup of the running jar")
    void backupStaysTheRunningJar() throws Exception {
        UpdateDownloader downloader = new UpdateDownloader(logger, JarServer.loopbackPolicy());
        installer.install(release(server.url("/heimdall.jar"), JarServer.sha256(JAR)), downloader);
        assertArrayEquals(JAR, Files.readAllBytes(ownJar));

        String wrong = JarServer.sha256("something else".getBytes(StandardCharsets.UTF_8));
        assertThrows(DownloadRefusedException.class, () -> installer.install(
                release(server.url("/heimdall.jar"), wrong), downloader));

        assertTrue(installer.revert(ownJar));
        assertArrayEquals(old, Files.readAllBytes(ownJar), "the undo restores what is running");
    }

    @Test
    @DisplayName("a jar in plugins/ that is not the running version gets no backup")
    void otherVersionOnDiskIsNotBackedUp() throws Exception {
        try (java.util.zip.ZipOutputStream zip =
                new java.util.zip.ZipOutputStream(Files.newOutputStream(ownJar))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("plugin.yml"));
            zip.write("name: Heimdall\nversion: 0.0.1-not-running\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        UpdateDownloader downloader = new UpdateDownloader(logger, JarServer.loopbackPolicy());
        installer.install(release(server.url("/heimdall.jar"), JarServer.sha256(JAR)), downloader);

        assertFalse(Files.exists(dataDirectory.resolve(InPlaceJar.PREVIOUS)));
        assertFalse(installer.revert(ownJar));
        assertTrue(logger.logged(LogLevel.WARN, "not the running"), logger.records().toString());
    }

    /** What a release jar carries that says which version it is. */
    private static byte[] jarOf(String version) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("plugin.yml"));
            zip.write(("name: Heimdall\nversion: " + version + "\n").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    @Test
    @DisplayName("an update installed while a fallback core runs keeps the existing backup")
    void existingBackupSurvivesAnInstallOverAnotherVersion() throws Exception {
        Path previous = dataDirectory.resolve(InPlaceJar.PREVIOUS);
        Files.createDirectories(previous.getParent());
        byte[] running = jarOf(BuildConstants.VERSION);
        Files.write(previous, running);
        Files.write(ownJar, jarOf("99.0.0"));

        UpdateDownloader downloader = new UpdateDownloader(logger, JarServer.loopbackPolicy());
        installer.install(release(server.url("/heimdall.jar"), JarServer.sha256(JAR)), downloader);

        assertArrayEquals(running, Files.readAllBytes(previous));
        assertTrue(installer.revert(ownJar), "it is the running version, so an undo may use it");
        assertArrayEquals(running, Files.readAllBytes(ownJar));
    }

    @Test
    @DisplayName("an undo does not install a kept backup of some other version")
    void olderBackupIsNotUsedForAnUndo() throws Exception {
        Path previous = dataDirectory.resolve(InPlaceJar.PREVIOUS);
        Files.createDirectories(previous.getParent());
        byte[] older = jarOf("0.0.1");
        Files.write(previous, older);
        Files.write(ownJar, jarOf("99.0.0"));

        UpdateDownloader downloader = new UpdateDownloader(logger, JarServer.loopbackPolicy());
        installer.install(release(server.url("/heimdall.jar"), JarServer.sha256(JAR)), downloader);

        assertFalse(installer.revert(ownJar));
        assertArrayEquals(JAR, Files.readAllBytes(ownJar));
        assertArrayEquals(older, Files.readAllBytes(previous));
    }
}
