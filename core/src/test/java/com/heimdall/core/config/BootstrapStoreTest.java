package com.heimdall.core.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.log.LogLevel;
import com.heimdall.core.log.RecordingLogger;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Reading and writing {@code bootstrap.yml}, including the states that are not errors. */
class BootstrapStoreTest {

    private final RecordingLogger logger = new RecordingLogger(true);

    private BootstrapStore storeIn(Path dir) {
        return new BootstrapStore(logger, dir.resolve("bootstrap.yml"));
    }

    private static void write(Path dir, String yaml) throws IOException {
        Files.write(dir.resolve("bootstrap.yml"), yaml.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(Path dir) throws IOException {
        return new String(Files.readAllBytes(dir.resolve("bootstrap.yml")), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("a missing file is the not-configured state, not a failure")
    void missingFileIsNotConfigured(@TempDir Path dir) {
        BootstrapStore store = storeIn(dir);

        assertFalse(store.exists());
        BootstrapConfig config = store.load();
        assertFalse(config.isConfigured());
        assertEquals(BootstrapConfig.defaults(), config);
        assertTrue(logger.at(LogLevel.SEVERE).isEmpty(), "a fresh install must not log an error");
        assertTrue(logger.at(LogLevel.WARN).isEmpty());
    }

    @Test
    void savedConfigRoundTrips(@TempDir Path dir) throws IOException {
        BootstrapStore store = storeIn(dir);
        BootstrapConfig config = BootstrapConfig.builder()
                .endpoint("https://api.bifrost.gg")
                .tokenId("tok_123")
                .token("s3cr3t")
                .serverId("survival")
                .role(ServerRole.ENFORCER)
                .debug(true)
                // The 1e additions: the login budget, the update knobs and the local-disable set all
                // have to survive a round trip, since bootstrap.yml is the only place they live.
                .timeoutMs(1500)
                .retries(1)
                .retryDelayMs(750)
                .updatesCheckEnabled(false)
                .updatesNotifyAdmins(false)
                .updatesCheckIntervalHours(6)
                .disabledModules("whitelist rolesync")
                .identityCheck(IdentityCheckPolicy.STRICT)
                .instanceFingerprint("panel:9f0b1a2c-dead-beef")
                .build();

        store.save(config);

        assertTrue(store.exists());
        assertEquals(config, storeIn(dir).load());
    }

    @Test
    @DisplayName("the login budget, update knobs and local disable set are read from the file")
    void operationalKnobsAreRead(@TempDir Path dir) throws IOException {
        write(dir, "endpoint: https://bot.example\n"
                + "token: shhh\n"
                + "timeoutMs: 1500\n"
                + "retries: 1\n"
                + "retryDelayMs: 750\n"
                + "updatesCheckEnabled: false\n"
                + "updatesNotifyAdmins: false\n"
                + "updatesCheckIntervalHours: 6\n"
                + "disabledModules: whitelist rolesync\n");

        BootstrapConfig config = storeIn(dir).load();

        assertEquals(1500, config.timeoutMs());
        assertEquals(1, config.retries());
        assertEquals(750, config.retryDelayMs());
        assertFalse(config.updatesCheckEnabled(), "an operator must be able to turn the check off");
        assertFalse(config.updatesNotifyAdmins());
        assertEquals(6, config.updatesCheckIntervalHours());
        assertEquals("whitelist rolesync", config.disabledModules());
    }

    @Test
    @DisplayName("a file that predates these keys reads their defaults, not zero")
    void missingKnobsDefaultRatherThanZero(@TempDir Path dir) throws IOException {
        write(dir, "endpoint: https://bot.example\ntoken: shhh\n");

        BootstrapConfig config = storeIn(dir).load();

        assertEquals(BootstrapConfig.DEFAULT_TIMEOUT_MS, config.timeoutMs());
        assertEquals(BootstrapConfig.DEFAULT_RETRIES, config.retries());
        assertTrue(config.updatesCheckEnabled(),
                "an absent updatesCheckEnabled must default ON — a pre-1e file did not silently "
                        + "disable its own update check");
        assertEquals("", config.disabledModules());
    }

    @Test
    void everyFieldIsRead(@TempDir Path dir) throws IOException {
        write(dir, "endpoint: https://bot.example/\n"
                + "tokenId: tok_abc\n"
                + "token: shhh\n"
                + "serverId: creative\n"
                + "role: gatekeeper\n"
                + "identityCheck: strict\n"
                + "instanceFingerprint: 'host:box-a|/srv/mc/plugins/heimdall'\n"
                + "debug: true\n");

        BootstrapConfig config = storeIn(dir).load();

        assertEquals("https://bot.example", config.endpoint(), "the trailing slash is normalised away");
        assertEquals("tok_abc", config.tokenId());
        assertEquals("shhh", config.token());
        assertEquals("creative", config.serverId());
        assertEquals(ServerRole.GATEKEEPER, config.role());
        assertEquals(IdentityCheckPolicy.STRICT, config.identityCheck());
        assertEquals("host:box-a|/srv/mc/plugins/heimdall", config.instanceFingerprint());
        assertTrue(config.debug());
        assertTrue(config.isConfigured());
    }

    @Test
    @DisplayName("a fork's release repository round-trips, and the official one is never written")
    void releaseRepoIsWrittenOnlyWhenChanged(@TempDir Path dir) throws IOException {
        BootstrapStore store = storeIn(dir);
        BootstrapConfig official = BootstrapConfig.builder().serverId("survival").build();
        store.save(official);

        assertFalse(read(dir).contains("updatesReleaseRepo"),
                "the default must not be written out as an invitation to edit it:\n" + read(dir));
        assertEquals(BootstrapConfig.OFFICIAL_RELEASE_REPO, store.load().updatesReleaseRepo());
        assertTrue(store.load().usesOfficialReleaseRepo());

        BootstrapConfig fork = official.toBuilder().updatesReleaseRepo("Someone/heimdall-fork").build();
        store.save(fork);

        BootstrapConfig loaded = storeIn(dir).load();
        assertEquals("Someone/heimdall-fork", loaded.updatesReleaseRepo());
        assertFalse(loaded.usesOfficialReleaseRepo());
        assertEquals(fork, loaded);
    }

    @Test
    @DisplayName("going back to the official release repository is saved, not resurrected from the file")
    void releaseRepoBackToOfficialSticks(@TempDir Path dir) throws IOException {
        BootstrapStore store = storeIn(dir);
        BootstrapConfig fork = BootstrapConfig.builder().serverId("survival")
                .updatesReleaseRepo("Someone/heimdall-fork").build();
        store.save(fork);

        // Before the key was in KNOWN_KEYS, the unknown-key pass copied the old fork value back.
        store.save(fork.toBuilder().updatesReleaseRepo("").build());

        assertTrue(storeIn(dir).load().usesOfficialReleaseRepo(), read(dir));
        assertFalse(read(dir).contains("Someone/heimdall-fork"), read(dir));
    }

    @Test
    @DisplayName("the auto-update mode and the feed opt-out round-trip, with their defaults written")
    void autoUpdateAndAnnouncementsRoundTrip(@TempDir Path dir) throws IOException {
        BootstrapStore store = storeIn(dir);
        BootstrapConfig defaults = BootstrapConfig.builder().serverId("survival").build();
        assertEquals("", defaults.updatesAuto());
        assertTrue(defaults.announcementsEnabled());
        store.save(defaults);
        assertTrue(read(dir).contains("updatesAuto"), read(dir));
        assertTrue(read(dir).contains("announcementsEnabled: true"), read(dir));
        assertEquals(defaults, storeIn(dir).load());

        BootstrapConfig chosen = defaults.toBuilder().updatesAuto("off")
                .announcementsEnabled(false).build();
        store.save(chosen);
        BootstrapConfig loaded = storeIn(dir).load();
        assertEquals("off", loaded.updatesAuto(), "off must not be read back as a YAML boolean");
        assertFalse(loaded.announcementsEnabled());
        assertEquals(chosen, loaded);
    }

    @Test
    @DisplayName("remote commands default on, round-trip off, and an unreadable value means off")
    void remoteCommands(@TempDir Path dir) throws IOException {
        write(dir, "serverId: survival\n");
        BootstrapConfig absent = storeIn(dir).load();
        assertTrue(absent.remoteCommands(), "a file from before the key keeps working as it did");

        storeIn(dir).save(absent.toBuilder().remoteCommands(false).build());
        assertTrue(read(dir).contains("remoteCommands: false"), read(dir));
        assertFalse(storeIn(dir).load().remoteCommands());

        write(dir, "serverId: survival\nremoteCommands: flase\n");
        assertFalse(storeIn(dir).load().remoteCommands());
    }

    @Test
    @DisplayName("remote commands stay on only while every entry in the file plainly says true")
    void remoteCommandsNeedAPlainTrue(@TempDir Path dir) throws IOException {
        for (String on : new String[] {
                "remoteCommands: true", "remoteCommands: yes  # was false", "remoteCommands: \"true\"",
                "'remoteCommands' : on", "# remoteCommands: false", "debug: true # remoteCommands: false",
                "remoteCommands: true\nremoteCommands: true"}) {
            write(dir, "serverId: survival\n" + on + "\n");
            assertTrue(storeIn(dir).load().remoteCommands(), on);
            assertTrue(storeIn(dir).save(BootstrapConfig.defaults()).remoteCommands(), on);
        }
        for (String off : new String[] {
                "remoteCommands: false", "remoteCommands: flase", "remoteCommands:",
                "remoteCommands: \"false\"", "remotecommands: false", "remoteCommands: [true]",
                "remoteCommands: false\nremoteCommands: true",
                "remoteCommands: true\nremoteCommands: false",
                "remoteCommands: true\n  false", "  remoteCommands:false"}) {
            write(dir, "serverId: survival\n" + off + "\n");
            assertFalse(storeIn(dir).load().remoteCommands(), off);
            // From a config read before that edit, which still says true.
            assertFalse(storeIn(dir).save(BootstrapConfig.defaults()).remoteCommands(), off);
            assertTrue(read(dir).contains("remoteCommands: false"), read(dir));
            assertFalse(storeIn(dir).load().remoteCommands(), off);

            // And the owner gets it back with one edit of the file the save left.
            write(dir, read(dir).replace("remoteCommands: false", "remoteCommands: true"));
            assertTrue(storeIn(dir).load().remoteCommands(), off);
        }
    }

    @Test
    @DisplayName("a save over an unparsable file keeps the off it was carrying")
    void saveOverAnUnparsableFileKeepsOff(@TempDir Path dir) throws IOException {
        for (String broken : new String[] {
                "serverId: survival\nremoteCommands:false\n",
                "endpoint: [unclosed\nremoteCommands: false\n"}) {
            write(dir, broken);
            assertFalse(storeIn(dir).save(BootstrapConfig.defaults()).remoteCommands(), broken);
            assertFalse(storeIn(dir).load().remoteCommands(), broken);
        }

        Files.write(dir.resolve("bootstrap.yml"),
                "remoteCommands: false\n".getBytes(StandardCharsets.UTF_16));
        assertFalse(storeIn(dir).save(BootstrapConfig.defaults()).remoteCommands());
    }

    @Test
    @DisplayName("a console entry in disabledModules is honoured in any form and survives a save")
    void consoleStaysDisabled(@TempDir Path dir) throws IOException {
        for (String off : new String[] {
                "disabledModules: console", "disabledModules: [bridge, console]",
                "disabledModules: bridge, console", "disabledModules:\n  - console",
                "disabledModules: Console", "disabledModules: console\ndisabledModules: ''",
                "disabledModules:\n  - console\ndisabledModules: ''",
                "disabledModules:\n- bridge\n\n# why\n- console\ndisabledModules: ''",
                "DisabledModules:\n  - console", "\"disabledmodules\": console",
                "disabledModules:\n  - console\ndebug true", "disabledModules: [\nconsole]\ndebug true",
                "settings:\n  disabledModules:\n  - console", "x: {disabledModules: console}"}) {
            write(dir, "serverId: survival\n" + off + "\n");
            assertTrue(modules(storeIn(dir).load()).contains("console"), off);
            assertTrue(modules(storeIn(dir).save(BootstrapConfig.defaults())).contains("console"), off);
            assertTrue(modules(storeIn(dir).load()).contains("console"), off);
        }

        write(dir, "serverId: survival\ndisabledModules: console\n");
        BootstrapConfig released = storeIn(dir).save(BootstrapConfig.defaults(), true);
        assertEquals("", released.disabledModules(), "/hd enable console is the save that may");
        assertEquals("", storeIn(dir).load().disabledModules());

        write(dir, "disabledModules: ''  # console\nserverId: x\n");
        assertEquals("", storeIn(dir).load().disabledModules());
    }

    @Test
    @DisplayName("only the exact keys switch console commands off, not text that contains their names")
    void unrelatedTextIsNotASwitch(@TempDir Path dir) throws IOException {
        for (String unrelated : new String[] {
                "disabledModulesNote: console is on", "disabledModules-note: console",
                "myDisabledModules: console", "notes: disabledModules used to say console",
                "disabledModules: bridge\nconsoleNote: console",
                "disabledModules:\n  - bridge\nother:\n  - console",
                "disabledModules: ''\nother: [console]",
                "settings:\n  disabledModules: bridge\n  note: console",
                "x: {disabledModules: bridge, note: console}",
                "remoteCommandsNote: 'false'", "allowRemoteCommands: false",
                "notes: |\n  remoteCommands is documented in the readme\n  see remoteCommands: false",
                "notes: hello, remoteCommands false",
                "notes: \"a, remoteCommands: false\"", "settings:\n  remoteCommands: true"}) {
            write(dir, "serverId: survival\n" + unrelated + "\n");
            logger.clear();
            BootstrapConfig loaded = storeIn(dir).load();
            assertTrue(loaded.remoteCommands(), unrelated);
            assertFalse(modules(loaded).contains("console"), unrelated);
            BootstrapConfig saved = storeIn(dir).save(loaded);
            assertTrue(saved.remoteCommands(), unrelated);
            assertFalse(modules(saved).contains("console"), unrelated);
            assertTrue(logger.at(LogLevel.WARN).isEmpty(), logger.records().toString());
        }
    }

    @Test
    @DisplayName("an exact remoteCommands key in an unusual place or form is off, and the line is named")
    void unusualFormsAreOffWithAWarning(@TempDir Path dir) throws IOException {
        for (String unusual : new String[] {
                "settings:\n  remoteCommands: false", "settings: {debug: true, remoteCommands: false}",
                "x:\n- remoteCommands: no", "x:\n  remoteCommands false", "? remoteCommands\n: true",
                "x: 1\n\u00a0remoteCommands: false",
                // On as YAML reads it, but not plainly: refused until it is written as one plain entry.
                "x: 1\nremoteCommands: !!bool true", "x: 1\n!!str remoteCommands: true"}) {
            write(dir, "serverId: survival\n" + unusual + "\n");
            assertOffAt(dir, unusual.startsWith("?") || unusual.startsWith("settings: {") ? 2 : 3);
        }
        write(dir, "{\"serverId\": \"survival\",\n \"remoteCommands\": true, \"debug\": true}\n");
        assertOffAt(dir, 2);
        write(dir, "{serverId: survival, remoteCommands: true}\n");
        assertOffAt(dir, 1);
    }

    @Test
    @DisplayName("releasing console drops every spelling of it, and leaves other modules disabled")
    void releaseSticks(@TempDir Path dir) throws IOException {
        for (String off : new String[] {
                "disabledModules: Console bridge", "disabledModules: bridge\ndisabledmodules: console",
                "disabledModules: [bridge, CONSOLE]\nDisabledModules:\n  - console"}) {
            write(dir, "serverId: survival\nfuture: 1\n" + off + "\n");
            BootstrapStore store = storeIn(dir);
            BootstrapConfig config = store.load();
            assertTrue(modules(config).contains("console"), off);

            BootstrapConfig released = store.save(config, true);
            assertEquals("bridge", released.disabledModules(), off);
            assertTrue(store.consoleDisabledLines().isEmpty(), read(dir));
            assertEquals("bridge", storeIn(dir).load().disabledModules(), read(dir));
            assertEquals("bridge", storeIn(dir).save(released).disabledModules(), read(dir));
            assertTrue(read(dir).contains("future"), read(dir));
        }
    }

    @Test
    @DisplayName("releasing console while another setting still disables it keeps it off")
    void nestedEntryOutlivesTheRelease(@TempDir Path dir) throws IOException {
        write(dir, "serverId: survival\nsettings:\n  disabledModules: console\n");
        BootstrapStore store = storeIn(dir);

        BootstrapConfig released = store.save(store.load(), true);

        assertEquals("console", released.disabledModules());
        assertEquals(released, storeIn(dir).load(), "what runs now is what the next start runs");
        List<Integer> lines = store.consoleDisabledLines();
        assertEquals(1, lines.size());
        assertEquals("  disabledModules: console",
                read(dir).split("\n")[lines.get(0).intValue() - 1]);
    }

    @Test
    @DisplayName("console switched off by the text alone is logged once per boot, with its line")
    void consoleOffByTextIsLogged(@TempDir Path dir) throws IOException {
        write(dir, "serverId: survival\ndisabledmodules: console\n");
        BootstrapStore store = storeIn(dir);
        store.load();
        store.load();
        assertEquals(1, logger.at(LogLevel.WARN).size(), logger.records().toString());
        assertTrue(logger.logged(LogLevel.WARN, "(line 2)"));
        store.read();
        assertEquals(2, logger.at(LogLevel.WARN).size(), "a reload says it again");

        logger.clear();
        write(dir, "serverId: survival\ndisabledModules: [bridge, console]\n");
        storeIn(dir).load();
        assertTrue(logger.at(LogLevel.WARN).isEmpty(), "an ordinary entry needs no explaining");
    }

    private void assertOffAt(Path dir, int line) throws IOException {
        logger.clear();
        assertFalse(storeIn(dir).load().remoteCommands(), read(dir));
        assertTrue(logger.logged(LogLevel.WARN, "(line " + line + ")"),
                read(dir) + logger.records());
    }

    private static List<String> modules(BootstrapConfig config) {
        return Arrays.asList(config.disabledModules().split(" "));
    }

    @Test
    @DisplayName("read refuses a file it cannot use, and load falls back with both switches off")
    void unusableFileIsRefused(@TempDir Path dir) throws IOException {
        assertEquals(BootstrapConfig.defaults(), storeIn(dir).read(), "no file is a fresh install");
        assertTrue(storeIn(dir).load().remoteCommands());

        for (String unusable : new String[] {
                "", "# only a comment\n", "just-a-string\n", "- a\n- b\n", "remoteCommands:false\n",
                "token: top-secret\nendpoint: [unclosed\n"}) {
            write(dir, unusable);
            BootstrapStore store = storeIn(dir);
            BootstrapUnreadableException refused =
                    assertThrows(BootstrapUnreadableException.class, store::read, unusable);
            assertTrue(refused.getMessage().contains("bootstrap.yml"), refused.getMessage());
            assertFalse(refused.getMessage().contains("top-secret"), refused.getMessage());
            assertFalse(store.load().remoteCommands(), unusable);
            assertEquals("console", store.load().disabledModules(), unusable);
        }

        Files.delete(dir.resolve("bootstrap.yml"));
        Files.createDirectory(dir.resolve("bootstrap.yml"));
        assertThrows(BootstrapUnreadableException.class, () -> storeIn(dir).read());
    }

    @Test
    @DisplayName("a parse problem names the line and column and repeats nothing from the file")
    void parseProblemQuotesNothing(@TempDir Path dir) throws IOException {
        String[][] cases = {
                {"serverId: x\ntoken: *hmdl_abc123\n", "line 2, column 8"},
                {"serverId: x\ntoken: !hmdl_abc123 y\n", "line 2, column 8"},
                {"token: hmdl_abc123\ndebug true\nserverId: x\n", "line 2, column 1"},
                {"debug true\ntoken: hmdl_abc123\n", "line 2, column 6, or the line before"},
                {"token: \"hmdl_abc123\nserverId: x\n", "line 1, column 8"},
                {"timeoutMs: !!int hmdl_abc123\n", "not valid YAML"}};
        for (String[] broken : cases) {
            write(dir, broken[0]);
            BootstrapStore store = storeIn(dir);
            String message = assertThrows(
                    BootstrapUnreadableException.class, store::read, broken[0]).getMessage();
            assertTrue(message.contains(broken[1]), message);
            assertFalse(message.contains("hmdl_abc123"), message);
            store.load();
            store.save(BootstrapConfig.defaults());
        }
        assertFalse(logger.records().toString().contains("hmdl_abc123"), logger.records().toString());
    }

    @Test
    @DisplayName("relayChatEarly is off unless the file says otherwise, and survives a save")
    void relayChatEarlyRoundTrips(@TempDir Path dir) throws IOException {
        BootstrapStore store = storeIn(dir);
        BootstrapConfig defaults = BootstrapConfig.builder().serverId("survival").build();
        assertFalse(defaults.relayChatEarly());
        store.save(defaults);
        assertTrue(read(dir).contains("relayChatEarly: false"), read(dir));

        store.save(defaults.toBuilder().relayChatEarly(true).build());
        assertTrue(storeIn(dir).load().relayChatEarly());
    }

    @Test
    @DisplayName("a hand-typed bare off is the off mode, not unset")
    void bareOffIsTheOffMode(@TempDir Path dir) throws IOException {
        write(dir, "serverId: survival\nupdatesAuto: off\n");

        assertEquals("off", storeIn(dir).load().updatesAuto());
    }

    @Test
    @DisplayName("a blank release repository means the official one")
    void blankReleaseRepoIsOfficial(@TempDir Path dir) throws IOException {
        write(dir, "serverId: survival\nupdatesReleaseRepo: \"  \"\n");

        assertEquals(BootstrapConfig.OFFICIAL_RELEASE_REPO, storeIn(dir).load().updatesReleaseRepo());
    }

    @Test
    @DisplayName("a key this version does not know survives a load/save cycle")
    void unknownKeysArePreserved(@TempDir Path dir) throws IOException {
        write(dir, "endpoint: https://bot.example\n"
                + "tokenId: tok_abc\n"
                + "token: shhh\n"
                + "futureFeature: enabled\n");

        BootstrapStore store = storeIn(dir);
        BootstrapConfig config = store.load();
        store.save(config.toBuilder().serverId("survival").build());

        String written = read(dir);
        assertTrue(written.contains("futureFeature"),
                "rolling a fleet back a version must not delete the newer version's settings:\n" + written);
        assertTrue(written.contains("survival"));
    }

    @Test
    @DisplayName("unknown keys survive a save that was never preceded by a load")
    void unknownKeysSurviveASaveWithoutALoad(@TempDir Path dir) throws IOException {
        write(dir, "endpoint: https://bot.example\n"
                + "tokenId: tok_abc\n"
                + "token: shhh\n"
                + "futureFeature: enabled\n");

        // A setup flow writing a fresh config, or a second store over the same path. Remembering
        // the unknown keys from an earlier load() would silently delete them here.
        storeIn(dir).save(BootstrapConfig.builder()
                .endpoint("https://bot.example")
                .tokenId("tok_abc")
                .token("shhh")
                .serverId("survival")
                .build());

        assertTrue(read(dir).contains("futureFeature"),
                "the store must not need load-before-save to be non-destructive:\n" + read(dir));
    }

    @Test
    @DisplayName("a key removed from the file between load and save is not resurrected")
    void unknownKeysTrackTheFileNotTheLastLoad(@TempDir Path dir) throws IOException {
        write(dir, "endpoint: https://bot.example\nfutureFeature: enabled\n");
        BootstrapStore store = storeIn(dir);
        BootstrapConfig config = store.load();

        // Something else rewrites the file — another plugin version, an operator with an editor.
        write(dir, "endpoint: https://bot.example\ndifferentFeature: on\n");
        store.save(config);

        String written = read(dir);
        assertTrue(written.contains("differentFeature"), written);
        assertFalse(written.contains("futureFeature"),
                "the file is the source of truth, not a snapshot taken at load time");
    }

    @Test
    @DisplayName("a corrupt existing file does not stop the setup flow writing a good one")
    void saveOverACorruptFileStillWrites(@TempDir Path dir) throws IOException {
        write(dir, "endpoint: [unclosed\n");

        storeIn(dir).save(BootstrapConfig.builder()
                .endpoint("https://bot.example")
                .tokenId("tok")
                .token("shhh")
                .build());

        assertEquals("https://bot.example", storeIn(dir).load().endpoint());
        assertFalse(logger.at(LogLevel.WARN).isEmpty(),
                "losing the old file's unknown keys is worth a line");
    }

    @Test
    @DisplayName("a save over a broken file keeps the whole old file next to it, permissions included")
    void brokenFileIsKept(@TempDir Path dir) throws IOException {
        Path copy = dir.resolve("bootstrap.yml.broken");
        for (String broken : new String[] {
                "endpoint: https://bot.example\ndebug true\ntoken: shhh\nfuture: 1\n",
                "just-a-string\n", "# only a comment\n"}) {
            logger.clear();
            write(dir, broken);
            boolean posix = Files.getFileStore(dir).supportsFileAttributeView("posix");
            if (posix) {
                Files.setPosixFilePermissions(dir.resolve("bootstrap.yml"),
                        PosixFilePermissions.fromString("rw-r-----"));
            }
            BootstrapStore store = storeIn(dir);
            store.save(store.load().toBuilder().debug(true).build());

            assertEquals(broken, new String(Files.readAllBytes(copy), StandardCharsets.UTF_8));
            if (posix) {
                assertEquals("rw-r-----",
                        PosixFilePermissions.toString(Files.getPosixFilePermissions(copy)));
            }
            assertEquals(1, logger.at(LogLevel.WARN).stream()
                    .filter(line -> line.message.contains(copy.toString())).count());
            assertTrue(storeIn(dir).load().debug());
        }
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(2, files.count(), "no temp file is left");
        }

        byte[] kept = Files.readAllBytes(copy);
        storeIn(dir).save(BootstrapConfig.defaults());
        write(dir, "");
        storeIn(dir).save(BootstrapConfig.defaults());
        assertArrayEquals(kept, Files.readAllBytes(copy), "a readable or empty file is not copied");
    }

    @Test
    @DisplayName("a broken file that cannot be copied is not overwritten")
    void noCopyNoSave(@TempDir Path dir) throws IOException {
        String broken = "token: shhh\ndebug true\n";
        write(dir, broken);
        Files.createDirectories(dir.resolve("bootstrap.yml.broken").resolve("in-the-way"));

        IOException refused = assertThrows(
                IOException.class, () -> storeIn(dir).save(BootstrapConfig.defaults()));

        assertTrue(refused.getMessage().contains("could not be copied"), refused.getMessage());
        assertTrue(refused.getMessage().contains("line 2"), refused.getMessage());
        assertEquals(broken, read(dir));
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(2, files.count(), "no temp file is left");
        }
    }

    @Test
    @DisplayName("a malformed file is reported and treated as absent")
    void malformedFileDoesNotThrow(@TempDir Path dir) throws IOException {
        write(dir, "endpoint: [unclosed\n");

        BootstrapConfig config = storeIn(dir).load();

        assertFalse(config.isConfigured());
        assertEquals(1, logger.at(LogLevel.SEVERE).size(),
                "the operator has to be told why their server thinks it is unconfigured");
    }

    @Test
    @DisplayName("an empty file is reported, once however often the boot loads it")
    void emptyFileIsReported(@TempDir Path dir) throws IOException {
        write(dir, "# nothing but a comment\n");
        BootstrapStore store = storeIn(dir);

        assertFalse(store.load().isConfigured());
        assertFalse(store.load().isConfigured());

        assertEquals(1, logger.at(LogLevel.SEVERE).size());
    }

    @Test
    @DisplayName("a non-mapping document is refused rather than half-read")
    void scalarDocumentIsRejected(@TempDir Path dir) throws IOException {
        write(dir, "just-a-string\n");

        assertFalse(storeIn(dir).load().isConfigured());
        assertEquals(1, logger.at(LogLevel.SEVERE).size(),
                "an operator whose config is the wrong shape has to be told which file");
        assertTrue(logger.at(LogLevel.SEVERE).get(0).message.contains("bootstrap.yml"));
    }

    @Test
    @DisplayName("a quoted boolean still means true")
    void quotedBooleanIsRead(@TempDir Path dir) throws IOException {
        write(dir, "debug: \"true\"\n");
        assertTrue(storeIn(dir).load().debug());

        write(dir, "debug: yes\n");
        assertTrue(storeIn(dir).load().debug());

        write(dir, "debug: nonsense\n");
        assertFalse(storeIn(dir).load().debug());
    }

    @Test
    void unknownRoleWarnsAndFallsBackToAuto(@TempDir Path dir) throws IOException {
        write(dir, "role: overlord\n");

        assertEquals(ServerRole.AUTO, storeIn(dir).load().role());
        assertEquals(1, logger.at(LogLevel.WARN).size());
        assertTrue(logger.at(LogLevel.WARN).get(0).message.contains("overlord"),
                "the warning has to quote the value the operator actually typed");
    }

    @Test
    @DisplayName("a file written before the identity check existed loads with the defaults")
    void legacyFileHasNoIdentityKeys(@TempDir Path dir) throws IOException {
        write(dir, "endpoint: https://bot.example\n"
                + "tokenId: tok_abc\n"
                + "token: shhh\n"
                + "serverId: survival\n");

        BootstrapConfig config = storeIn(dir).load();

        assertEquals(IdentityCheckPolicy.AUTO, config.identityCheck());
        assertEquals("", config.instanceFingerprint(),
                "a blank fingerprint is what makes the first boot after an upgrade adopt silently");
        assertTrue(logger.at(LogLevel.WARN).isEmpty(), "an upgrade must not warn about nothing");
    }

    @Test
    @DisplayName("an unknown identityCheck warns once and falls back to auto")
    void unknownIdentityCheckWarnsAndFallsBackToAuto(@TempDir Path dir) throws IOException {
        write(dir, "identityCheck: paranoid\n");

        assertEquals(IdentityCheckPolicy.AUTO, storeIn(dir).load().identityCheck());
        assertEquals(1, logger.at(LogLevel.WARN).size());
        assertTrue(logger.at(LogLevel.WARN).get(0).message.contains("paranoid"),
                "the warning has to quote the value the operator actually typed");
    }

    @Test
    @DisplayName("the plugin-written keys are saved below the operator-facing ones")
    void identityKeysAreWritten(@TempDir Path dir) throws IOException {
        storeIn(dir).save(BootstrapConfig.builder()
                .endpoint("https://bot.example")
                .token("shhh")
                .instanceFingerprint("host:box-a|/srv/mc/plugins/heimdall")
                .build());

        String written = read(dir);
        assertTrue(written.contains("identityCheck: auto"), written);
        assertTrue(written.contains("instanceFingerprint:"), written);
        assertTrue(written.indexOf("identityCheck") < written.indexOf("timeoutMs"),
                "identityCheck belongs with the other things an operator sets:\n" + written);
        assertTrue(written.indexOf("instanceFingerprint") > written.indexOf("disabledModules"),
                "the plugin-written appendix goes last:\n" + written);
    }

    @Test
    @DisplayName("saving leaves no temp files behind")
    void saveIsAtomicAndTidy(@TempDir Path dir) throws IOException {
        BootstrapStore store = storeIn(dir);
        store.save(BootstrapConfig.builder().endpoint("https://a").tokenId("t").token("s").build());
        store.save(BootstrapConfig.builder().endpoint("https://b").tokenId("t").token("s").build());

        try (Stream<Path> files = Files.list(dir)) {
            List<String> names = files.map(p -> p.getFileName().toString()).collect(Collectors.toList());
            assertEquals(1, names.size(), "a stray .tmp accumulates on every save: " + names);
            assertEquals("bootstrap.yml", names.get(0));
        }
        assertEquals("https://b", storeIn(dir).load().endpoint());
    }

    @Test
    @DisplayName("the file is created even when its directory does not exist yet")
    void saveCreatesTheDirectory(@TempDir Path dir) throws IOException {
        Path nested = dir.resolve("plugins").resolve("Heimdall");
        BootstrapStore store = new BootstrapStore(logger, nested.resolve("bootstrap.yml"));

        store.save(BootstrapConfig.builder().endpoint("https://a").tokenId("t").token("s").build());

        assertTrue(Files.isRegularFile(nested.resolve("bootstrap.yml")));
    }

    @Test
    @DisplayName("a learned role round-trips, and is only written when there is one")
    void learnedRoleRoundTripsAndIsOmittedWhenUnset(@TempDir Path dir) throws IOException {
        BootstrapStore store = storeIn(dir);
        BootstrapConfig plain = BootstrapConfig.builder()
                .endpoint("https://bot.example").token("shhh").build();
        store.save(plain);
        assertFalse(read(dir).contains("learnedRole"),
                "most servers never learn a role, and a learnedRole: auto line in every file would "
                        + "read as a setting");

        store.save(plain.toBuilder().learnedRole(ServerRole.STANDALONE).build());
        assertTrue(read(dir).contains("learnedRole: standalone"));
        assertEquals(ServerRole.STANDALONE, store.load().learnedRole());
        assertEquals(ServerRole.AUTO, store.load().role(),
                "the learned value must never leak into the operator's role:");

        store.save(store.load().toBuilder().learnedRole(ServerRole.AUTO).build());
        assertFalse(read(dir).contains("learnedRole"),
                "clearing it has to remove the key, not leave a stale one for the next load");
        assertEquals(ServerRole.AUTO, store.load().learnedRole());
    }

    @Test
    @DisplayName("a hand-edited learnedRole other than standalone reads as nothing learned")
    void handEditedLearnedRoleIsIgnored(@TempDir Path dir) throws IOException {
        write(dir, "endpoint: https://bot.example\ntoken: shhh\nlearnedRole: enforcer\n");

        assertEquals(ServerRole.AUTO, storeIn(dir).load().learnedRole());
    }
}
