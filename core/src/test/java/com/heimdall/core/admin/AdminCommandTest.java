package com.heimdall.core.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.BuildConstants;
import com.heimdall.core.command.CommandSource;
import com.heimdall.core.config.BootstrapConfig;
import com.heimdall.core.config.BootstrapStore;
import com.heimdall.core.config.ServerRole;
import com.heimdall.core.http.model.OffenseType;
import com.heimdall.core.log.RecordingLogger;
import com.heimdall.core.testing.Await;
import com.heimdall.core.testing.FakeCommandSource;
import com.heimdall.core.testing.FakePlatform;
import com.heimdall.core.testing.RecordingCommands;
import com.heimdall.core.update.InstallOutcome;
import com.heimdall.core.util.Registration;
import com.heimdall.core.wiring.HeimdallRuntime;
import com.heimdall.stubbot.StubBot;
import com.heimdall.stubbot.StubBotConfig;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The admin command tree, driven the way a console drives it.
 *
 * <p>The reason this file can exist at all is the reason the tree was moved into core: v2's was a
 * {@code switch} inside a 1,086-line {@code JavaPlugin}, so the only way to find out whether
 * {@code /hwl cache cleanup} worked on the proxy was to start a proxy — and it did not, for a year,
 * because the branch was never written there. Here every verb takes a {@link FakeCommandSource} and
 * says what it said.
 *
 * <p>The tests below are about the things that would otherwise be silently wrong: a verb that is
 * registered but unreachable, a permission gate that does not gate, a subcommand missing on one
 * platform, and a deprecated alias that either nags on every use or never mentions itself at all.
 */
class AdminCommandTest {

    private final RecordingLogger logger = new RecordingLogger(true);

    @TempDir
    Path dataDir;

    private FakePlatform platform;
    private HeimdallRuntime runtime;
    private BootstrapStore store;
    private Registration installed = Registration.NONE;
    private FakeCommandSource admin;

    @BeforeEach
    void setUp() {
        platform = new FakePlatform(ServerRole.STANDALONE, dataDir);
        store = new BootstrapStore(logger, dataDir.resolve("bootstrap.yml"));
        runtime = HeimdallRuntime.builder(logger, platform).bootstrapStore(store).build();
        admin = FakeCommandSource.player("Adam").grant(AdminCommand.PERMISSION);
    }

    @AfterEach
    void tearDown() {
        installed.close();
        runtime.close();
    }

    private RecordingCommands commands() {
        return platform.commandRegistry();
    }

    private AdminContext.Builder context() {
        return AdminContext.builder(runtime)
                .role(ServerRole.STANDALONE)
                .pluginVersion(BuildConstants.VERSION);
    }

    private void install(AdminContext.Builder context) {
        installed = AdminCommand.install(
                commands(), context.build(), "hd", Collections.singletonList("heimdall"));
    }

    private void install() {
        install(context());
    }

    private List<String> say(String... args) {
        admin.clearMessages();
        assertTrue(commands().run(admin, "hd", args), "the handler must claim the invocation");
        return new ArrayList<String>(admin.messageText());
    }

    @Nested
    @DisplayName("the label is threaded, not hardcoded")
    class Label {

        @Test
        @DisplayName("a proxy's usage strings say /hdp, not /hd")
        void proxyUsageUsesHdp() {
            installed = AdminCommand.install(commands(), context().label("hdp").build(),
                    "hdp", Collections.singletonList("heimdallproxy"));

            admin.clearMessages();
            assertTrue(commands().run(admin, "hdp", "setup"));
            assertTrue(anyContains(new ArrayList<String>(admin.messageText()), "/hdp setup"),
                    "on Velocity the verb is hdp, so /hdp setup must not reply 'Usage: /hd setup'");
            assertFalse(anyContains(new ArrayList<String>(admin.messageText()), "/hd setup"));
        }
    }

    @Nested
    @DisplayName("enable / disable — the offline escape hatch")
    class LocalToggle {

        @Test
        @DisplayName("disable persists to bootstrap.yml and status shows it")
        void disablePersistsAndShows() {
            // A registered module the command can actually act on.
            runtime.modules().register(module("whitelist"));
            install();

            assertTrue(anyContains(say("disable"), "off locally"),
                    "no argument disables the whitelist — v2's 'let everyone in'");
            assertTrue(runtime.locallyDisabledModules().contains("whitelist"));
            BootstrapConfig onDisk = new BootstrapStore(logger, dataDir.resolve("bootstrap.yml")).load();
            assertTrue(onDisk.disabledModules().contains("whitelist"),
                    "the override has to survive a restart, or it is no escape hatch");

            assertTrue(anyContains(say("status"), "Locally disabled: whitelist"));

            assertTrue(anyContains(say("enable", "whitelist"), "dashboard controls it again"));
            assertFalse(runtime.locallyDisabledModules().contains("whitelist"));
        }

        @Test
        @DisplayName("enable console says when another setting in the file still disables it")
        void enableConsoleNamesWhatItCannotRemove() throws Exception {
            runtime.close();
            java.nio.file.Files.write(dataDir.resolve("bootstrap.yml"),
                    "debug: false\nsettings:\n  disabledModules: console\n"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            runtime = HeimdallRuntime.builder(logger, platform).bootstrapStore(store).build();
            runtime.modules().register(module("console"));
            install();

            List<String> said = say("enable", "console");

            assertTrue(anyContains(said, "still disables console at line "
                    + store.consoleDisabledLines().get(0)), said.toString());
            assertFalse(anyContains(said, "Cleared the local override"), said.toString());
        }

        @Test
        @DisplayName("on a server started on a broken file, each says so, where, and what to do")
        void brokenFileIsExplained() throws Exception {
            runtime.close();
            java.nio.file.Path file = dataDir.resolve("bootstrap.yml");
            byte[] broken = "token: shhh\ndebug true\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.nio.file.Files.write(file, broken);
            runtime = HeimdallRuntime.builder(logger, platform).bootstrapStore(store).build();
            install();

            for (String[] command : new String[][] {
                    {"disable", "health"}, {"enable", "health"}, {"debug", "on"}}) {
                List<String> said = say(command);
                assertTrue(anyContains(said, "Nothing was saved"), said.toString());
                assertTrue(anyContains(said, "line 2"), said.toString());
                assertTrue(anyContains(said, "run /hd reload"), said.toString());
            }
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                    broken, java.nio.file.Files.readAllBytes(file));
        }

        @Test
        @DisplayName("disabling a module this build does not have says so")
        void unknownModule() {
            install();
            assertTrue(anyContains(say("disable", "teleport"), "no module called"));
        }
    }

    private static com.heimdall.core.module.HeimdallModule module(final String id) {
        return new com.heimdall.core.module.HeimdallModule() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public java.util.Set<String> capabilities() {
                return Collections.emptySet();
            }

            @Override
            public java.util.Set<ServerRole> roles() {
                return Collections.emptySet();
            }

            @Override
            public void enable(com.heimdall.core.module.ModuleContext ctx) {
            }

            @Override
            public void disable() {
            }
        };
    }

    private static boolean anyContains(List<String> lines, String needle) {
        for (String line : lines) {
            if (line.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    @Nested
    @DisplayName("registration")
    class RegistrationShape {

        @Test
        @DisplayName("claims the verb, its spelled-out alias, and the deprecated v2 name")
        void registersBothNames() {
            install();

            assertTrue(commands().has("hd"));
            assertTrue(commands().has(AdminCommand.DEPRECATED_NAME),
                    "every v2 install's runbooks and staff macros say /hwl; removing it outright "
                            + "makes 'Unknown command' the first thing a migrating server sees");
            assertEquals(Collections.singletonList("heimdall"),
                    commands().spec("hd").aliases());
            assertEquals("", commands().spec("hd").permission(),
                    "one node cannot say 'admin or a punishment node', so the tree gates per verb");
            assertEquals(commands().spec("hd").permission(),
                    commands().spec(AdminCommand.DEPRECATED_NAME).permission(),
                    "the alias must be gated exactly as the real verb is, or it is a way round it");
        }

        @Test
        @DisplayName("closing the handle takes both away")
        void unregisters() {
            install();

            installed.close();
            installed = Registration.NONE;

            assertFalse(commands().has("hd"));
            assertFalse(commands().has(AdminCommand.DEPRECATED_NAME));
        }

        @Test
        @DisplayName("a sender who may run no verb is refused, and told nothing else")
        void permissionGated() {
            install();
            FakeCommandSource nobody = FakeCommandSource.player("Griefer");

            assertTrue(commands().run(nobody, "hd", "status"));
            assertEquals(Collections.singletonList("You do not have permission to use that."),
                    new ArrayList<String>(nobody.messageText()));
            nobody.clearMessages();
            assertTrue(commands().run(nobody, AdminCommand.DEPRECATED_NAME));
            assertEquals(Collections.singletonList("You do not have permission to use that."),
                    new ArrayList<String>(nobody.messageText()),
                    "not the help listing, and not the once-per-start /hwl notice either");
        }

        @Test
        @DisplayName("the console can run everything, which is what the setup flow needs")
        void consoleIsAllowed() {
            install();
            FakeCommandSource console = FakeCommandSource.console();

            assertTrue(commands().run(console, "hd", "status"));
            assertFalse(console.messageText().isEmpty());
        }
    }

    @Nested
    @DisplayName("dispatch")
    class Dispatch {

        @Test
        @DisplayName("no arguments lists every verb, and the deprecated alias is not one of them")
        void helpListsTheTree() {
            install();

            List<String> lines = say();

            for (String verb : Arrays.asList("setup", "status", "reload", "modules", "test",
                    "cache", "offense", "ban", "tempban", "ipban", "mute", "tempmute", "unmute",
                    "unban", "unwarn", "freeze", "unfreeze", "rollback", "history", "dupeip", "iphistory",
                    "case", "version", "update", "autoupdate", "news", "debug")) {
                assertTrue(anyContains(lines, "/hd " + verb), "help should mention " + verb
                        + " but said: " + lines);
            }
            assertFalse(anyContains(lines, "/hd hwl"),
                    "help is for what to type next, not for what used to work");
        }

        @Test
        @DisplayName("an unknown verb says which one, then shows the tree")
        void unknownVerb() {
            install();

            List<String> lines = say("wibble");

            assertTrue(anyContains(lines, "No such subcommand"));
            assertTrue(anyContains(lines, "wibble"), "naming it is the difference between a typo "
                    + "an operator can see and a command they think is broken");
            assertTrue(anyContains(lines, "/hd status"));
        }

        @Test
        @DisplayName("the verb is matched case-insensitively, as a console will type it")
        void caseInsensitive() {
            install();

            assertTrue(anyContains(say("STATUS"), "Heimdall"));
        }
    }

    @Nested
    @DisplayName("the deprecated /hwl alias")
    class DeprecatedAlias {

        @Test
        @DisplayName("says the name changed once per start, then forwards quietly")
        void warnsOnceThenForwards() {
            install();

            admin.clearMessages();
            assertTrue(commands().run(admin, AdminCommand.DEPRECATED_NAME, "status"));
            List<String> first = new ArrayList<String>(admin.messageText());

            admin.clearMessages();
            assertTrue(commands().run(admin, AdminCommand.DEPRECATED_NAME, "status"));
            List<String> second = new ArrayList<String>(admin.messageText());

            assertTrue(anyContains(first, "v2's name"),
                    "somebody has to be told the verb moved: " + first);
            assertTrue(anyContains(first, "/hd"), "and told what to type instead");
            assertFalse(anyContains(second, "v2's name"),
                    "a notice attached to every use is one people learn to scroll past");
            assertTrue(anyContains(second, "Heimdall"),
                    "and it still has to actually run the command");
        }
    }

    @Nested
    @DisplayName("status")
    class Status {

        @Test
        @DisplayName("names every state an operator confuses, on an unconfigured server")
        void unconfigured() {
            install();

            List<String> lines = say("status");

            assertTrue(anyContains(lines, BuildConstants.VERSION));
            assertTrue(anyContains(lines, "standalone"), "the RESOLVED role, not the configured one");
            assertTrue(anyContains(lines, "not set up"),
                    "'not set up' and 'set up but unreachable' are different conversations");
            assertTrue(anyContains(lines, "Mirror"));
            assertTrue(anyContains(lines, "no self-updater in this build"));

            List<String> all = say("status", "all");
            assertTrue(anyContains(all, "whitelist mirror"));
            assertTrue(anyContains(all, "console tap"),
                    "the dropped-consumer count is reported here or nowhere: the drop cannot log "
                            + "for itself");
        }

        @Test
        @DisplayName("reports what the module surfaces say when they are installed")
        void withModuleSurfaces() {
            install(context()
                    .whitelist(new FakeWhitelist("41 entries (0 expired), etag=abc, last synced 3s ago"))
                    .offenses(new FakeOffenses()));

            List<String> lines = say("status", "modules");

            assertTrue(anyContains(lines, "41 entries"));
            assertTrue(anyContains(lines, "last synced"),
                    "the age is the part that answers the question: 41 entries looks equally healthy "
                            + "whether the last successful pull was a minute or a week ago");
        }
    }

    @Nested
    @DisplayName("update")
    class Update {

        @Test
        @DisplayName("runs its own check with no earlier one, and prints what it found")
        void needsNoEarlierCheck() throws InterruptedException {
            AnsweringUpdates updates = new AnsweringUpdates("Heimdall 3.0.0 is already the latest version.");
            install(context().updates(updates));

            List<String> lines = say("update");

            assertFalse(anyContains(lines, "version first"),
                    "update must not send the operator off to run a check by hand");
            assertTrue(updates.called.await(5, TimeUnit.SECONDS), "updateNow was never reached");
            assertTrue(eventuallyTold("already the latest version"), admin.messageText().toString());
        }
    }

    /** Polls for a line the async half sends after {@code updateNow} returns. */
    private boolean eventuallyTold(String text) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (admin.wasTold(text)) {
                return true;
            }
            Thread.sleep(10L);
        }
        return false;
    }

    /** An updater that knows of no update until asked, and answers {@code updateNow} with a line. */
    private static final class AnsweringUpdates implements UpdateAdmin {

        final CountDownLatch called = new CountDownLatch(1);
        private final String answer;

        AnsweringUpdates(String answer) {
            this.answer = answer;
        }

        @Override
        public boolean isSupported() {
            return true;
        }

        @Override
        public String currentVersion() {
            return "3.0.0";
        }

        @Override
        public boolean checkNow() {
            return false;
        }

        @Override
        public InstallOutcome updateNow(Object audience) {
            called.countDown();
            return InstallOutcome.upToDate(answer);
        }

        @Override
        public boolean isUpdateAvailable() {
            return false;
        }

        @Override
        public String latestVersion() {
            return "";
        }
    }

    @Nested
    @DisplayName("verbs that need a module")
    class WithoutModules {

        @Test
        @DisplayName("say the feature is not installed rather than doing nothing")
        void nonePathsAreHonest() {
            install();

            assertTrue(anyContains(say("cache", "stats"), "not running"));
            assertTrue(anyContains(say("test", "Steve"), "not running"));
            assertTrue(anyContains(say("offense", "types"), "not running"));
            assertTrue(anyContains(say("update"), "no self-updater"));
        }

        @Test
        @DisplayName("test with no argument shows its usage instead of probing nobody")
        void testNeedsAName() {
            install();

            assertTrue(anyContains(say("test"), "/hd test <player>"));
        }
    }

    @Nested
    @DisplayName("a punishment node is enough for its own verbs")
    class PunishmentNodes {

        private FakeCommandSource moderator;
        private RecordingPunishments punishments;

        @BeforeEach
        void installWithModule() {
            punishments = new RecordingPunishments();
            install(context().punishments(punishments));
            moderator = FakeCommandSource.player("Mod").grant("heimdall.punishments.ban");
        }

        @Test
        @DisplayName("heimdall.punishments.ban runs /hd ban and /hd tempban without heimdall.admin")
        void nodeRunsItsVerbs() {
            assertTrue(commands().run(moderator, "hd", "ban", "Steve", "griefing"));
            assertTrue(commands().run(moderator, AdminCommand.DEPRECATED_NAME, "tempban", "Steve", "1d"));

            assertEquals(Arrays.asList("ban", "tempban"), punishments.verbs,
                    "requiring heimdall.admin as well made the node useless without root aliases");
        }

        @Test
        @DisplayName("and nothing else: other verbs and the admin tree stay refused")
        void nodeRunsNothingElse() {
            moderator.clearMessages();
            assertTrue(commands().run(moderator, "hd", "unban", "Steve"));
            assertTrue(commands().run(moderator, "hd", "status"));
            assertTrue(commands().run(moderator, "hd", "import"));

            assertTrue(punishments.verbs.isEmpty(), "unban has its own node, import is admin-only");
            assertEquals(3, moderator.messageText().size());
            for (String line : moderator.messageText()) {
                assertEquals("You do not have permission to use that.", line);
            }
        }

        @Test
        @DisplayName("help and completion offer only the verbs the node runs")
        void helpAndCompletionAreFiltered() {
            moderator.clearMessages();
            assertTrue(commands().run(moderator, "hd"));
            List<String> help = new ArrayList<String>(moderator.messageText());

            assertTrue(anyContains(help, "/hd ban"));
            assertTrue(anyContains(help, "/hd tempban"));
            assertFalse(anyContains(help, "/hd setup"), "a moderator cannot run setup: " + help);
            assertFalse(anyContains(help, "/hd unban"));
            assertFalse(anyContains(help, context().build().runtime().connectionStatus()),
                    "the connection line is for administrators: " + help);
            assertEquals(Collections.singletonList("ban"),
                    commands().complete(moderator, "hd", "ban"),
                    "banlist is the history node's, so it is not offered");
            assertTrue(commands().complete(moderator, "hd", "status", "").isEmpty());
            assertFalse(commands().complete(moderator, "hd", "ban", "St").isEmpty());
        }

        @Test
        @DisplayName("each /hd verb is offered to the holder of its table node, and not to other nodes")
        void eachVerbTakesItsTableNode() {
            for (java.util.Map.Entry<String, String> verb
                    : com.heimdall.core.punish.PunishmentPermissions.byVerb().entrySet()) {
                FakeCommandSource holder = FakeCommandSource.player("Mod").grant(verb.getValue());
                assertTrue(commands().complete(holder, "hd").contains(verb.getKey()),
                        verb.getValue() + " must run /hd " + verb.getKey());
                for (String other : java.util.Arrays.asList("heimdall.punishments.ban",
                        "heimdall.punishments.mute", "heimdall.punishments.history")) {
                    if (!other.equals(verb.getValue())) {
                        assertFalse(commands().complete(FakeCommandSource.player("Other")
                                        .grant(other), "hd").contains(verb.getKey()),
                                other + " must not run /hd " + verb.getKey());
                    }
                }
            }
        }

        @Test
        @DisplayName("heimdall.admin still runs every punishment verb")
        void adminKeepsEveryVerb() {
            assertTrue(commands().run(admin, "hd", "unban", "Steve"));
            assertTrue(commands().run(admin, "hd", "import", "--dry-run"));

            assertEquals(Arrays.asList("unban", "import"), punishments.verbs);
        }

        @Test
        @DisplayName("plugin.yml lets every punishment node past the Bukkit descriptor gate")
        void descriptorListsEveryNode() throws Exception {
            List<String> declared = descriptorPermissions("hd");

            assertEquals(declared, descriptorPermissions(AdminCommand.DEPRECATED_NAME));
            assertTrue(declared.contains(AdminCommand.PERMISSION));
            java.util.Set<String> reachable = new java.util.TreeSet<String>();
            for (String node : declared) {
                if (node.equals(AdminCommand.PERMISSION)) {
                    continue;
                }
                List<String> verbs = commands().complete(
                        FakeCommandSource.player("Mod").grant(node), "hd");
                assertFalse(verbs.isEmpty(), node + " is in plugin.yml but runs no /hd verb");
                reachable.addAll(verbs);
            }
            java.util.Set<String> punishmentVerbs = new java.util.TreeSet<String>(
                    com.heimdall.core.punish.PunishmentPermissions.byVerb().keySet());
            assertEquals(punishmentVerbs, reachable,
                    "a node /hd accepts but plugin.yml omits is refused by Bukkit before /hd runs");
        }

        private List<String> descriptorPermissions(String command) throws Exception {
            java.nio.file.Path yml = java.nio.file.Paths.get("..", "app", "src", "main", "resources",
                    "plugin.yml");
            if (!java.nio.file.Files.isRegularFile(yml)) {
                yml = java.nio.file.Paths.get("app", "src", "main", "resources", "plugin.yml");
            }
            List<String> lines = java.nio.file.Files.readAllLines(
                    yml, java.nio.charset.StandardCharsets.UTF_8);
            boolean inCommand = false;
            for (String line : lines) {
                if (line.matches("^  \\S.*:\\s*$")) {
                    inCommand = line.trim().equals(command + ":");
                } else if (inCommand && line.trim().startsWith("permission:")) {
                    return Arrays.asList(line.trim().substring("permission:".length()).trim()
                            .split(";"));
                }
            }
            throw new AssertionError("no permission for " + command + " in " + yml);
        }
    }

    @Nested
    @DisplayName("punishment verbs")
    class Punishments {

        @Test
        @DisplayName("every verb reaches the module, with its args and flags intact")
        void everyVerbReachesTheModule() {
            RecordingPunishments punishments = new RecordingPunishments();
            install(context().punishments(punishments));

            say("ban", "Steve", "-s", "1d", "griefing");
            say("unban", "Steve");
            say("history", "Steve");

            assertEquals(Arrays.asList("ban", "unban", "history"), punishments.verbs);
            assertEquals(Arrays.asList("Steve", "-s", "1d", "griefing"), punishments.args.get(0),
                    "flags are the module's to parse, so the tree must not swallow or reorder them");
        }

        @Test
        @DisplayName("completion reaches the module too, with the partial word last")
        void completionReachesTheModule() {
            RecordingPunishments punishments = new RecordingPunishments();
            install(context().punishments(punishments));

            List<String> suggestions = commands().complete(admin, "hd", "ban", "-s", "Ste");

            assertEquals(Arrays.asList("ban"), punishments.completedVerbs);
            assertEquals(Arrays.asList("-s", "Ste"), punishments.completedArgs.get(0),
                    "the flags travel, because the module counts them to find the target");
            assertEquals(Collections.singletonList("Steve"), suggestions,
                    "the tree filters the module's answer by the partial word, as it does for "
                            + "every other subcommand");
        }

        @Test
        @DisplayName("a module with nothing to say completes nothing, rather than failing")
        void completionWithoutTheModule() {
            install();

            assertTrue(commands().complete(admin, "hd", "ban", "Ste").isEmpty());
        }

        @Test
        @DisplayName("a completer that throws costs a suggestion, not the command")
        void completionFailureIsContained() {
            install(context().punishments(new ThrowingPunishments()));

            assertTrue(commands().complete(admin, "hd", "ban", "Ste").isEmpty());
        }

        @Test
        @DisplayName("a dispatch failure names the exception type, never a bare word")
        void failureIsLegible() {
            install(context().punishments(new ThrowingPunishments()));

            List<String> lines = say("ban", "Steve");

            assertTrue(anyContains(lines, "IllegalStateException"),
                    "the reflective version reported NoSuchFieldException's message, which was the "
                            + "single word INSTANCE and named nothing an operator could act on");
            assertTrue(anyContains(lines, "the outbox is closed"));
        }

        @Test
        @DisplayName("without the module they say so rather than doing nothing")
        void withoutTheModule() {
            install();

            assertTrue(anyContains(say("ban", "Steve"), "not running"));
            assertTrue(anyContains(say("history", "Steve"), "not running"));
        }
    }

    @Nested
    @DisplayName("cache")
    class Cache {

        @Test
        @DisplayName("stats, clear and cleanup all reach the module — on every platform")
        void allThreeVerbsExist() {
            FakeWhitelist whitelist = new FakeWhitelist("2 entries (0 expired), etag=none");
            install(context().whitelist(whitelist));

            assertTrue(anyContains(say("cache", "stats"), "2 entries"));
            assertTrue(anyContains(say("cache", "clear"), "emptied"));
            assertTrue(anyContains(say("cache", "cleanup"), "Swept"));

            assertEquals(1, whitelist.cleared);
            assertEquals(1, whitelist.cleanups,
                    "v2's proxy build never grew a cleanup branch, and nothing anywhere said so");
        }

        @Test
        @DisplayName("clear says what it costs, because the cost is delayed")
        void clearWarnsAboutTheConsequence() {
            install(context().whitelist(new FakeWhitelist("2 entries")));

            assertTrue(anyContains(say("cache", "clear"), "refuse every player"),
                    "with the default whitelist-only fallback an empty mirror locks everybody out "
                            + "the next time the bot hiccups, and the poll that refills it is minutes away");
        }

        @Test
        @DisplayName("an unknown cache verb prints the four that exist")
        void unknownSubVerb() {
            install(context().whitelist(new FakeWhitelist("2 entries")));

            assertTrue(anyContains(say("cache", "nope"), "stats|clear|cleanup|sync"));
        }
    }

    @Test
    @DisplayName("a finished setup says when dashboard console commands are off, and how to turn them on")
    void setupMentionsConsoleCommands() throws Exception {
        String[][] files = {
                {"debug true\n", "remoteCommands: true", "/hd enable console"},
                {"remoteCommands: false\n", "remoteCommands: true", null},
                {"disabledModules: console\n", null, "/hd enable console"},
                {"debug: false\n", null, null}};
        try (StubBot bot = StubBot.start(
                StubBotConfig.withDemoFixtures().bindHost("127.0.0.1").port(0))) {
            for (int i = 0; i < files.length; i++) {
                installed.close();
                runtime.close();
                java.nio.file.Files.write(dataDir.resolve("bootstrap.yml"),
                        files[i][0].getBytes(java.nio.charset.StandardCharsets.UTF_8));
                platform = new FakePlatform(ServerRole.STANDALONE, dataDir);
                runtime = HeimdallRuntime.builder(logger, platform).bootstrapStore(store).build();
                install();
                bot.issueClaimCode("ABCD234" + (i + 5), "Survival");

                say("setup", "ABCD234" + (i + 5), bot.baseUrl());
                Await.until("setup to finish",
                        () -> anyContains(new ArrayList<String>(admin.messageText()), "Connecting now"));
                boolean expected = files[i][1] != null || files[i][2] != null;
                List<String> said = new ArrayList<String>(admin.messageText());
                assertEquals(expected, anyContains(said, "dashboard are off"), said.toString());
                assertEquals(files[i][1] != null, anyContains(said, "remoteCommands: true"));
                assertEquals(files[i][2] != null, anyContains(said, "/hd enable console"));
            }
        }
    }

    @Test
    @DisplayName("a reload that cannot read bootstrap.yml says so and what to do")
    void reloadOfAnUnreadableFile() throws Exception {
        install();
        BootstrapConfig before = runtime.bootstrap();
        java.nio.file.Files.write(dataDir.resolve("bootstrap.yml"),
                "endpoint: [unclosed\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        say("reload");
        com.heimdall.core.testing.Await.until("the refusal",
                () -> anyContains(new ArrayList<String>(admin.messageText()), "Not reloaded"));

        assertTrue(anyContains(new ArrayList<String>(admin.messageText()), "bootstrap.yml"));
        assertEquals(before, runtime.bootstrap());
    }

    @Nested
    @DisplayName("debug")
    class Debug {

        @Test
        @DisplayName("flips the logger and remembers it in bootstrap.yml")
        void togglesAndPersists() {
            install();

            assertTrue(anyContains(say("debug", "on"), "now"));

            assertTrue(logger.isDebugEnabled());
            BootstrapConfig onDisk = new BootstrapStore(logger, dataDir.resolve("bootstrap.yml")).load();
            assertTrue(onDisk.debug(),
                    "an operator turning debug on to catch an intermittent problem should not lose "
                            + "it the first time the server cycles");

            say("debug", "off");
            assertFalse(logger.isDebugEnabled());
        }

        @Test
        @DisplayName("a word that is neither on nor off is refused rather than guessed at")
        void refusesNonsense() {
            install();

            assertTrue(anyContains(say("debug", "maybe"), "on"));
            assertTrue(anyContains(say("debug", "maybe"), "off"));
        }

        @Test
        @DisplayName("with no argument it reports the current setting")
        void reportsCurrent() {
            install();

            assertTrue(anyContains(say("debug"), "currently"));
        }
    }

    @Nested
    @DisplayName("completion")
    class Completion {

        @Test
        @DisplayName("suggests verbs, filtered by what has been typed")
        void topLevel() {
            install();

            assertTrue(commands().complete(admin, "hd").contains("status"));
            assertEquals(Collections.singletonList("setup"), commands().complete(admin, "hd", "set"));
            assertTrue(commands().complete(admin, "hd", "zzz").isEmpty());
        }

        @Test
        @DisplayName("suggests a subcommand's own arguments")
        void secondLevel() {
            install(context().whitelist(new FakeWhitelist("0 entries")));

            assertTrue(commands().complete(admin, "hd", "cache", "").contains("cleanup"));
            assertEquals(Collections.singletonList("clear"),
                    commands().complete(admin, "hd", "cache", "cl").stream()
                            .filter(s -> s.equals("clear")).collect(java.util.stream.Collectors.toList()));
            assertTrue(commands().complete(admin, "hd", "debug", "o").containsAll(
                    Arrays.asList("on", "off")));
        }

        @Test
        @DisplayName("offers nothing to a sender who could not run it")
        void gatedByPermission() {
            install();

            assertTrue(commands().complete(FakeCommandSource.player("Griefer"), "hd").isEmpty(),
                    "a command somebody cannot run has no business advertising its arguments");
        }
    }

    @Nested
    @DisplayName("setup")
    class Setup {

        @Test
        @DisplayName("with no code it says where to get one")
        void needsACode() {
            install();

            List<String> lines = say("setup");

            assertTrue(anyContains(lines, "/hd setup <code> [endpoint]"));
            assertTrue(anyContains(lines, "dashboard"),
                    "the operator's next step is minting a code, not reading the source");
        }

        @Test
        @DisplayName("acknowledges before it blocks, naming the endpoint it will use")
        void acknowledgesFirst() {
            install();

            List<String> lines = say("setup", "ABCD2345");

            assertTrue(anyContains(lines, SetupSubcommand.DEFAULT_ENDPOINT),
                    "with nothing configured it falls back to the public bot, and says so — a claim "
                            + "against the wrong instance is the whitelabel failure mode");
        }

        @Test
        @DisplayName("an explicit endpoint wins, which is the whitelabel answer")
        void endpointArgumentWins() {
            install();

            List<String> lines = say("setup", "ABCD2345", "https://mc.example.test");

            assertTrue(anyContains(lines, "https://mc.example.test"));
            assertFalse(anyContains(lines, SetupSubcommand.DEFAULT_ENDPOINT));
        }
    }

    // ── Fakes ────────────────────────────────────────────────────────────────

    /** A whitelist module that is installed and counts what was asked of it. */
    private static final class FakeWhitelist implements WhitelistAdmin {

        private final String stats;
        int cleared;
        int cleanups;

        FakeWhitelist(String stats) {
            this.stats = stats;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String stats() {
            return stats;
        }

        @Override
        public void clear() {
            cleared++;
        }

        @Override
        public int cleanup() {
            cleanups++;
            return 3;
        }

        @Override
        public void syncNow() {
        }

        @Override
        public LoginProbe probe(String playerName) {
            return LoginProbe.forPlayer(playerName, "00000000-0000-0000-0000-000000000000")
                    .allowed(false)
                    .stage("the bot says they are not whitelisted")
                    .message("You are not whitelisted on this server.")
                    .build();
        }
    }

    /** A punishments module that records what the tree handed it. */
    private static final class RecordingPunishments implements PunishmentAdmin {

        private final List<String> verbs = new ArrayList<String>();
        private final List<List<String>> args = new ArrayList<List<String>>();
        private final List<String> completedVerbs = new ArrayList<String>();
        private final List<List<String>> completedArgs = new ArrayList<List<String>>();

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void onStaffCommand(CommandSource source, String verb, List<String> arguments) {
            verbs.add(verb);
            args.add(new ArrayList<String>(arguments));
        }

        @Override
        public List<String> complete(CommandSource source, String verb, List<String> arguments) {
            completedVerbs.add(verb);
            completedArgs.add(new ArrayList<String>(arguments));
            return Arrays.asList("Steve", "Alex");
        }
    }

    /** A punishments module that blows up, so the tree's own error path can be read. */
    private static final class ThrowingPunishments implements PunishmentAdmin {

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void onStaffCommand(CommandSource source, String verb, List<String> args) {
            throw new IllegalStateException("the outbox is closed");
        }

        @Override
        public List<String> complete(CommandSource source, String verb, List<String> args) {
            throw new IllegalStateException("the mirror is closed");
        }
    }

    /** An offenses module with one type, one of which is disabled. */
    private static final class FakeOffenses implements OffenseAdmin {

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void reload() {
        }

        @Override
        public List<OffenseType> types() {
            return Collections.singletonList(OffenseType.builder()
                    .typeId("cheating")
                    .displayName("Cheating")
                    .offenses(Arrays.asList("xray", "fly"))
                    .enabled(true)
                    .build());
        }
    }
}
