package com.heimdall.core.config;

import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.util.AtomicFiles;
import com.heimdall.core.util.Strings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.composer.ComposerException;
import org.yaml.snakeyaml.constructor.ConstructorException;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;

/**
 * Reads and writes {@code bootstrap.yml}.
 *
 * <p>Three properties this has that a plain "parse the YAML into fields" would not:
 *
 * <ul>
 *   <li><strong>A missing file is a state, not an error.</strong> {@link #exists()} is {@code
 *       false} and {@link #load()} hands back {@link BootstrapConfig#defaults()}, whose {@link
 *       BootstrapConfig#isConfigured()} is {@code false}. That is what drives the setup flow — a
 *       fresh install is the normal case, not a failure to be logged as one.
 *   <li><strong>Unknown keys survive a round trip.</strong> The parsed map is retained and merged
 *       back on save, so a newer plugin version writing a key this one has never heard of does not
 *       lose it when this version saves. Rolling a fleet back a version is otherwise silently
 *       destructive.
 *   <li><strong>Saves are atomic.</strong> See {@link AtomicFiles} — a half-written bootstrap file
 *       means a server that cannot find the bot at all on its next boot.
 * </ul>
 *
 * <p>A file that is there but cannot be read is not the same as no file. {@link #read()} refuses it,
 * so a reload can keep what is running. {@link #load()}, for boot, reports it and falls back to a
 * restricted configuration rather than throwing: the plugin has to start far enough to tell an
 * operator what is wrong with their config.
 *
 * <p><strong>Comments in a hand-edited file are lost on save</strong>, because SnakeYAML discards
 * them at parse time. The justification this used to carry — "saves come from the setup flow, which
 * only ever rewrites a file it wrote itself" — is still not the whole story now that {@code /hd
 * setup} exists: a v2 migration writes this file too, guild discovery saves over it unprompted the
 * moment it answers, and plenty of installs were hand-written before any of that.
 *
 * <p>It is still the right trade, for a different reason: the alternative is carrying a
 * comment-preserving YAML editor to protect four keys and a cache. What the loss is not allowed to
 * be is <em>surprising</em>, so the one field the plugin writes on its own initiative is named
 * {@link #KEY_GUILD_ID_CACHE} rather than something an operator might take for a setting — the name
 * says what it is, on disk, without needing a comment that would not survive anyway.
 *
 * <p>{@link #KEY_INSTANCE_FINGERPRINT} is the second key the plugin writes for itself, and gets the
 * same treatment: the README says it is plugin-written and not to be hand-edited, because a comment
 * saying so in the file would not survive the next save.
 *
 * <p>Unknown keys <em>are</em> preserved (departure D19); only the comments around them are not.
 */
public final class BootstrapStore {

    private static final String KEY_ENDPOINT = "endpoint";
    private static final String KEY_TOKEN_ID = "tokenId";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_SERVER_ID = "serverId";
    private static final String KEY_ROLE = "role";
    private static final String KEY_IDENTITY_CHECK = "identityCheck";
    private static final String KEY_DEBUG = "debug";
    private static final String KEY_TIMEOUT_MS = "timeoutMs";
    private static final String KEY_RETRIES = "retries";
    private static final String KEY_RETRY_DELAY_MS = "retryDelayMs";
    private static final String KEY_UPDATES_CHECK = "updatesCheckEnabled";
    private static final String KEY_UPDATES_NOTIFY = "updatesNotifyAdmins";
    private static final String KEY_UPDATES_INTERVAL = "updatesCheckIntervalHours";
    private static final String KEY_UPDATES_RELEASE_REPO = "updatesReleaseRepo";
    private static final String KEY_UPDATES_AUTO = "updatesAuto";
    private static final String KEY_ANNOUNCEMENTS = "announcementsEnabled";
    private static final String KEY_REMOTE_COMMANDS = "remoteCommands";
    private static final String KEY_RELAY_CHAT_EARLY = "relayChatEarly";
    private static final String KEY_DISABLED_MODULES = "disabledModules";

    /**
     * A <strong>cache</strong>, written by the plugin, not a setting an operator fills in.
     *
     * <p>The key is spelled {@code guildIdCache} on disk, and the suffix is doing real work. Comments
     * do not survive a save (see the class javadoc), so the name is the only place the file itself
     * can say "this is not yours to set" — and the failure it prevents is specific: an operator who
     * read a bare {@code guildId} as configuration and corrected it to the guild they meant would
     * produce a server that signs perfectly and reads somebody else's configuration, which is the
     * exact hazard departure D54 removed the setting for.
     *
     * <p>It lives in this file rather than beside it because it belongs to the same identity the
     * token does: copy {@code bootstrap.yml} to another box and the guild it names is still right.
     * {@code identify} answers it on every boot, and whatever that answers overwrites this.
     */
    private static final String KEY_GUILD_ID_CACHE = "guildIdCache";

    /**
     * Which instance these credentials were bound to.
     *
     * <p>The other key the plugin writes on its own initiative. It is recorded the first time a
     * configured install boots and compared on every boot after that, so that a copied server
     * directory is noticed instead of quietly joining the tunnel under the original's
     * {@code serverId}. See {@code com.heimdall.core.identity.InstanceFingerprint}.
     */
    private static final String KEY_INSTANCE_FINGERPRINT = "instanceFingerprint";

    /**
     * The role this server learned from the bot (see {@code BootstrapConfig#learnedRole()}).
     *
     * <p>The third key the plugin writes for itself, and the only one written only when it holds
     * something: most servers never learn a role, and a {@code learnedRole: auto} line in every
     * file would be one more thing for an operator to mistake for a setting.
     */
    private static final String KEY_LEARNED_ROLE = "learnedRole";

    /**
     * What the same cache was called before it was renamed.
     *
     * <p>Read, never written. 1d shipped the key as {@code guildId} for exactly as long as it took a
     * review to point out that the name reads like a setting, and any server that booted against
     * that build has one on disk. Dropping it would cost those servers one extra {@code identify}
     * per boot, which is harmless — but it would also mean silently discarding a key the plugin
     * itself wrote, and "the plugin deleted something out of my config" is a worse thing to be true
     * than a one-line migration.
     */
    private static final String LEGACY_KEY_GUILD_ID = "guildId";

    /** Every key this version knows how to interpret. Anything else is passed through untouched. */
    private static final Set<String> KNOWN_KEYS = new HashSet<String>(Arrays.asList(
            KEY_ENDPOINT, KEY_TOKEN_ID, KEY_TOKEN, KEY_SERVER_ID, KEY_ROLE, KEY_IDENTITY_CHECK,
            KEY_DEBUG, KEY_TIMEOUT_MS, KEY_RETRIES, KEY_RETRY_DELAY_MS,
            KEY_UPDATES_CHECK, KEY_UPDATES_NOTIFY, KEY_UPDATES_INTERVAL, KEY_UPDATES_RELEASE_REPO,
            KEY_UPDATES_AUTO, KEY_ANNOUNCEMENTS, KEY_REMOTE_COMMANDS, KEY_RELAY_CHAT_EARLY,
            KEY_DISABLED_MODULES,
            KEY_INSTANCE_FINGERPRINT, KEY_LEARNED_ROLE, KEY_GUILD_ID_CACHE, LEGACY_KEY_GUILD_ID));

    /** {@code module-console}'s id. Spelled here because core does not depend on the modules. */
    private static final String CONSOLE_MODULE_ID = "console";

    private final HeimdallLogger logger;
    private final Path file;

    /**
     * The failure the last {@link #load()} logged, or {@code null} when it had none. Kept so one
     * broken file is one error per boot.
     */
    private String loggedFailure;

    /** The warnings already given about the switches since the file was last read on request. */
    private final Set<String> loggedWarnings = new HashSet<String>();

    public BootstrapStore(HeimdallLogger logger, Path file) {
        if (logger == null || file == null) {
            throw new IllegalArgumentException("logger and file are required");
        }
        this.logger = logger;
        this.file = file;
    }

    /** The file this store reads and writes. */
    public Path file() {
        return file;
    }

    /** Whether {@code bootstrap.yml} is present. {@code false} means the setup flow has not run. */
    public boolean exists() {
        return Files.isRegularFile(file);
    }

    /**
     * Reads the file for a boot, which has to end with some configuration.
     *
     * <p>Never throws. No file is a fresh install and yields {@link BootstrapConfig#defaults()}. A
     * file that {@link #read()} refuses is logged once and yields {@link #restricted()}.
     */
    public synchronized BootstrapConfig load() {
        try {
            BootstrapConfig config = readFile();
            loggedFailure = null;
            return config;
        } catch (BootstrapUnreadableException unreadable) {
            // The platform and the runtime each load during one boot; the second adds nothing.
            if (!unreadable.getMessage().equals(loggedFailure)) {
                loggedFailure = unreadable.getMessage();
                logger.error(unreadable.getMessage() + " Starting as a server that is not set up, "
                        + "with console commands from the dashboard refused. Fix the file and "
                        + "reload or restart.", unreadable.getCause());
            }
            return restricted();
        }
    }

    /**
     * Why the last {@link #load()} fell back to a restricted configuration, or {@code null} when it
     * read the file. While it is not null, what was loaded says nothing about what is in the file.
     */
    public synchronized String loadFailure() {
        return loggedFailure;
    }

    /**
     * What a server runs on when its file is there and says nothing readable: the defaults, with
     * both switches over dashboard console commands off, since the file may have said so.
     *
     * <p>No other module is switched off. The rest of them protect the server (a cached ban list, a
     * whitelist), and turning those off would open it rather than restrict it.
     */
    private static BootstrapConfig restricted() {
        return BootstrapConfig.builder()
                .remoteCommands(false)
                .disabledModules(CONSOLE_MODULE_ID)
                .build();
    }

    /**
     * Reads the file, filling in defaults for any setting it does not mention.
     *
     * <p>No file yields {@link BootstrapConfig#defaults()}.
     *
     * @throws BootstrapUnreadableException if the file is there but cannot be opened or parsed, is
     *     empty, or is not a set of keys and values. A caller that already has a configuration
     *     keeps it.
     */
    public synchronized BootstrapConfig read() {
        loggedWarnings.clear();
        return readFile();
    }

    private BootstrapConfig readFile() {
        if (Files.notExists(file)) {
            return BootstrapConfig.defaults();
        }

        String text;
        Map<String, Object> raw;
        try {
            text = readText();
            raw = parse(text);
        } catch (IOException e) {
            throw new BootstrapUnreadableException("Could not read " + file + ": " + e + ".", e);
        } catch (RuntimeException e) {
            throw new BootstrapUnreadableException(
                    "Could not parse " + file + ": " + parseProblem(e) + ".", null);
        }
        if (raw == null) {
            throw new BootstrapUnreadableException(
                    file + " is empty or does not contain \"key: value\" settings.", null);
        }

        BootstrapConfig.Builder builder = BootstrapConfig.builder();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (KEY_ENDPOINT.equals(key)) {
                builder.endpoint(asString(value));
            } else if (KEY_TOKEN_ID.equals(key)) {
                builder.tokenId(asString(value));
            } else if (KEY_TOKEN.equals(key)) {
                builder.token(asString(value));
            } else if (KEY_SERVER_ID.equals(key)) {
                builder.serverId(asString(value));
            } else if (KEY_ROLE.equals(key)) {
                builder.role(parseRole(asString(value)));
            } else if (KEY_IDENTITY_CHECK.equals(key)) {
                builder.identityCheck(parseIdentityCheck(asString(value)));
            } else if (KEY_DEBUG.equals(key)) {
                builder.debug(asBoolean(value));
            } else if (KEY_TIMEOUT_MS.equals(key)) {
                builder.timeoutMs((int) asLong(value, BootstrapConfig.DEFAULT_TIMEOUT_MS));
            } else if (KEY_RETRIES.equals(key)) {
                builder.retries((int) asLong(value, BootstrapConfig.DEFAULT_RETRIES));
            } else if (KEY_RETRY_DELAY_MS.equals(key)) {
                builder.retryDelayMs((int) asLong(value, BootstrapConfig.DEFAULT_RETRY_DELAY_MS));
            } else if (KEY_UPDATES_CHECK.equals(key)) {
                builder.updatesCheckEnabled(asBooleanOr(value, true));
            } else if (KEY_UPDATES_NOTIFY.equals(key)) {
                builder.updatesNotifyAdmins(asBooleanOr(value, true));
            } else if (KEY_UPDATES_INTERVAL.equals(key)) {
                builder.updatesCheckIntervalHours(
                        asLong(value, BootstrapConfig.DEFAULT_UPDATE_INTERVAL_HOURS));
            } else if (KEY_UPDATES_RELEASE_REPO.equals(key)) {
                builder.updatesReleaseRepo(asString(value));
            } else if (KEY_UPDATES_AUTO.equals(key)) {
                // YAML 1.1 reads a bare `off` as false. Taken back to the word it was, since a
                // boolean here can only ever have been someone typing the mode name.
                builder.updatesAuto(value instanceof Boolean
                        ? (((Boolean) value).booleanValue() ? "" : "off") : asString(value));
            } else if (KEY_ANNOUNCEMENTS.equals(key)) {
                builder.announcementsEnabled(asBooleanOr(value, true));
            } else if (KEY_REMOTE_COMMANDS.equals(key)) {
                // Decided below, from the text as well as the parsed value.
                continue;
            } else if (KEY_RELAY_CHAT_EARLY.equals(key)) {
                builder.relayChatEarly(asBoolean(value));
            } else if (KEY_DISABLED_MODULES.equals(key)) {
                builder.disabledModules(asModuleIds(value));
            } else if (KEY_INSTANCE_FINGERPRINT.equals(key)) {
                builder.instanceFingerprint(asString(value));
            } else if (KEY_LEARNED_ROLE.equals(key)) {
                builder.learnedRole(parseRole(asString(value)));
            } else if (KEY_GUILD_ID_CACHE.equals(key)) {
                builder.guildId(asString(value));
            } else if (LEGACY_KEY_GUILD_ID.equals(key) && !raw.containsKey(KEY_GUILD_ID_CACHE)) {
                // Migration, one way. Guarded so a file carrying both — a downgrade and re-upgrade —
                // takes the current key rather than whichever the map iterated last.
                builder.guildId(asString(value));
            }
        }
        boolean allowed = allowsRemoteCommands(text, raw);
        if (!allowed && !Boolean.FALSE.equals(raw.get(KEY_REMOTE_COMMANDS))) {
            // Off for a reason the owner may not see by looking: a typo, or a second entry.
            warnRemoteCommandsOff(text);
        }
        builder.remoteCommands(allowed);
        BootstrapConfig config = builder.build();
        if (!disablesConsole(text, raw)) {
            return config;
        }
        if (!namesConsole(raw)) {
            warnConsoleOff(text);
        }
        return withConsoleDisabled(config);
    }

    /**
     * Whether nothing in the file argues against dashboard console commands.
     *
     * <p>No {@code remoteCommands} entry means on, as it did before the key existed. Any entry has
     * to say so plainly: an unreadable or blank value, a missing space after the colon, or a second
     * entry that disagrees all mean off, because whoever wrote one was restricting the server.
     */
    private boolean allowsRemoteCommands(String text, Map<String, Object> raw) {
        // UTF-16 text decodes to letters separated by NULs. What it says cannot be searched for.
        if (text.indexOf('\0') >= 0) {
            return false;
        }
        if (raw != null && raw.containsKey(KEY_REMOTE_COMMANDS)
                && !asBooleanOr(raw.get(KEY_REMOTE_COMMANDS), false)) {
            return false;
        }
        return OwnerSwitches.remoteCommandsOffLines(text).isEmpty();
    }

    private void warnRemoteCommandsOff(String text) {
        List<Integer> lines = OwnerSwitches.remoteCommandsOffLines(text);
        warnOnce(KEY_REMOTE_COMMANDS + " in " + file + " does not plainly say true" + at(lines)
                + ", so console commands from the dashboard are refused. To allow them, leave one "
                + "entry there, " + KEY_REMOTE_COMMANDS + ": true, and reload.");
    }

    private void warnConsoleOff(String text) {
        warnOnce("The console module is disabled by " + file
                + at(OwnerSwitches.consoleDisabledLines(text)) + ", although not as an ordinary "
                + KEY_DISABLED_MODULES + " entry, so console commands from the dashboard are "
                + "refused. To allow them, remove console there and reload.");
    }

    /** The platform and the runtime each load during one boot; the second adds nothing. */
    private void warnOnce(String message) {
        if (loggedWarnings.add(message)) {
            logger.warn(message);
        }
    }

    private static String at(List<Integer> lines) {
        return lines.isEmpty()
                ? "" : " (line " + lines.toString().replaceAll("[\\[\\]]", "") + ")";
    }

    /**
     * The 1-based lines of the file as it is now that disable the console module, empty when none
     * does or it cannot be read. After {@link #save(BootstrapConfig, boolean)} has released the
     * module, these are the ones only the owner can take out: an entry inside some other setting.
     */
    public synchronized List<Integer> consoleDisabledLines() {
        try {
            return OwnerSwitches.consoleDisabledLines(readText());
        } catch (IOException unreadable) {
            return Collections.emptyList();
        }
    }

    private static boolean disablesConsole(String text, Map<String, Object> raw) {
        return text.indexOf('\0') >= 0
                || !OwnerSwitches.consoleDisabledLines(text).isEmpty()
                || namesConsole(raw);
    }

    private static boolean namesConsole(Map<String, Object> raw) {
        return raw != null
                && OwnerSwitches.namesConsole(asModuleIds(raw.get(KEY_DISABLED_MODULES)));
    }

    private static boolean hasConsoleDisabled(BootstrapConfig config) {
        return Arrays.asList(config.disabledModules().split("\\s+")).contains(CONSOLE_MODULE_ID);
    }

    private static BootstrapConfig withoutConsoleDisabled(BootstrapConfig config) {
        List<String> ids = new ArrayList<String>();
        for (String id : config.disabledModules().split("\\s+")) {
            if (!CONSOLE_MODULE_ID.equalsIgnoreCase(id)) {
                ids.add(id);
            }
        }
        return config.toBuilder().disabledModules(String.join(" ", ids)).build();
    }

    private static BootstrapConfig withConsoleDisabled(BootstrapConfig config) {
        if (hasConsoleDisabled(config)) {
            return config;
        }
        return config.toBuilder()
                .disabledModules((config.disabledModules() + " " + CONSOLE_MODULE_ID).trim())
                .build();
    }

    /**
     * {@link #save(BootstrapConfig, boolean)} for every caller that is not switching the console
     * module back on.
     */
    public BootstrapConfig save(BootstrapConfig config) throws IOException {
        return save(config, false);
    }

    /**
     * Writes the config, preserving any keys in the file this version does not understand.
     *
     * <p>The unknown keys are re-read from disk <strong>here</strong>, not remembered from an
     * earlier {@link #load()}. That is the difference between a store you have to use in the right
     * order and one you cannot get wrong: a caller that saves without having loaded first — a
     * setup flow writing a fresh config, a second {@code BootstrapStore} over the same path — would
     * otherwise silently delete a newer version's settings, and the tell would be a config file
     * that quietly lost a field on downgrade.
     *
     * <p><strong>A save never turns dashboard console commands on by itself.</strong> Most saves are
     * the plugin recording something of its own, from a config read before the owner last edited the
     * file. If the file on disk now says off, by either switch, that is what gets written and what
     * is returned, and the caller has to run on the returned config.
     *
     * <p><strong>A file that cannot be read or parsed is copied to {@link #brokenCopy()}
     * first.</strong> What it holds, credentials included, cannot be carried over, and the owner may
     * be one typed character away from having it back. Without that copy nothing is saved.
     *
     * <p>Synchronized with {@link #load()}, so two threads cannot interleave a read-modify-write of
     * the same file.
     *
     * @param consoleReleased whether an admin has just switched the console module back on here,
     *     which is the one save that may drop it from {@code disabledModules}. It drops every spelling
     *     of the id and of the key. Where another setting still holds such an entry the module stays
     *     disabled, as it would be after the next load: see {@link #consoleDisabledLines()}
     * @return the config as written
     * @throws IOException if the file could not be written, or is broken and could not be copied
     */
    public synchronized BootstrapConfig save(BootstrapConfig requested, boolean consoleReleased)
            throws IOException {
        if (requested == null) {
            throw new IllegalArgumentException("config is required");
        }
        String text = "";
        Map<String, Object> raw = null;
        BootstrapConfig config =
                consoleReleased ? withoutConsoleDisabled(requested) : requested;
        if (!Files.notExists(file)) {
            boolean read = false;
            String problem = null;
            try {
                text = readText();
                read = true;
                raw = parse(text);
                if (raw == null && !text.trim().isEmpty()) {
                    problem = "it does not contain \"key: value\" settings";
                }
            } catch (IOException | RuntimeException e) {
                problem = read ? parseProblem((RuntimeException) e) : "it cannot be read: " + e;
            }
            if (problem != null) {
                keepBrokenFile(problem);
            }
            if (config.remoteCommands() && !(read && allowsRemoteCommands(text, raw))) {
                config = config.toBuilder().remoteCommands(false).build();
                warnRemoteCommandsOff(text);
            }
            if (!consoleReleased && !hasConsoleDisabled(config)
                    && (!read || disablesConsole(text, raw))) {
                if (!namesConsole(raw)) {
                    warnConsoleOff(text);
                }
                config = withConsoleDisabled(config);
            }
        }
        Map<String, Object> document = new LinkedHashMap<String, Object>();
        document.put(KEY_ENDPOINT, config.endpoint());
        document.put(KEY_TOKEN_ID, config.tokenId());
        document.put(KEY_TOKEN, config.token());
        document.put(KEY_SERVER_ID, config.serverId());
        document.put(KEY_ROLE, config.role().wireName());
        document.put(KEY_IDENTITY_CHECK, config.identityCheck().wireName());
        document.put(KEY_DEBUG, Boolean.valueOf(config.debug()));
        // Written unconditionally rather than only-when-non-default. A file that omits them reads
        // the defaults back (load() fills any missing key), but writing them makes bootstrap.yml a
        // complete statement of the login budget and the update cadence — which is what an operator
        // migrating from v2 needs to be able to see and edit, since these are the one place v3 can
        // actually control them (see the BootstrapConfig class note).
        document.put(KEY_TIMEOUT_MS, Integer.valueOf(config.timeoutMs()));
        document.put(KEY_RETRIES, Integer.valueOf(config.retries()));
        document.put(KEY_RETRY_DELAY_MS, Integer.valueOf(config.retryDelayMs()));
        document.put(KEY_UPDATES_CHECK, Boolean.valueOf(config.updatesCheckEnabled()));
        document.put(KEY_UPDATES_NOTIFY, Boolean.valueOf(config.updatesNotifyAdmins()));
        document.put(KEY_UPDATES_INTERVAL, Long.valueOf(config.updatesCheckIntervalHours()));
        // Only when an operator changed it, unlike the keys above: it is a fork's knob, and writing
        // the official default into every bootstrap.yml would invite editing a security setting
        // nobody needs to touch (departure D87).
        if (!config.usesOfficialReleaseRepo()) {
            document.put(KEY_UPDATES_RELEASE_REPO, config.updatesReleaseRepo());
        }
        // Written always, blank included, so an operator reading the file finds the setting
        // /hd autoupdate changes. Blank means "never chosen" and keeps the opt-in reminder on.
        document.put(KEY_UPDATES_AUTO, config.updatesAuto());
        document.put(KEY_ANNOUNCEMENTS, Boolean.valueOf(config.announcementsEnabled()));
        document.put(KEY_REMOTE_COMMANDS, Boolean.valueOf(config.remoteCommands()));
        document.put(KEY_RELAY_CHAT_EARLY, Boolean.valueOf(config.relayChatEarly()));
        document.put(KEY_DISABLED_MODULES, config.disabledModules());
        // The last known keys are the appendix the plugin maintains for itself: which instance
        // these credentials were bound to, any role learned from the bot, and the guild the token
        // last resolved to. They sit below
        // the fields the operator was actually asked for. The legacy guildId spelling is
        // deliberately not written back, so a file rewritten by this version ends up with one key
        // rather than two saying the same thing.
        document.put(KEY_INSTANCE_FINGERPRINT, config.instanceFingerprint());
        if (config.learnedRole() != ServerRole.AUTO) {
            document.put(KEY_LEARNED_ROLE, config.learnedRole().wireName());
        }
        document.put(KEY_GUILD_ID_CACHE, config.guildId());
        document.putAll(unknownKeys(raw, consoleReleased));

        String saved = dumper().dump(document);
        AtomicFiles.writeUtf8(file, saved);
        final BootstrapConfig written =
                consoleReleased && !OwnerSwitches.consoleDisabledLines(saved).isEmpty()
                        ? withConsoleDisabled(config) : config;
        logger.debug(() -> "Wrote " + file + " (" + written + ")");
        return written;
    }

    /** Where {@link #save} puts a file it cannot read before replacing it. */
    public Path brokenCopy() {
        return file.resolveSibling(file.getFileName() + ".broken");
    }

    /**
     * Copies the file as it is, permissions included because it can hold the token. An older copy is
     * only replaced by a complete new one.
     */
    private void keepBrokenFile(String problem) throws IOException {
        Path copy = brokenCopy();
        try {
            Path temp = Files.createTempFile(
                    copy.toAbsolutePath().getParent(), copy.getFileName().toString(), ".tmp");
            try {
                Files.copy(file, temp, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.COPY_ATTRIBUTES);
                if (!Files.isRegularFile(temp)) {
                    throw new IOException(file + " is not a file");
                }
                AtomicFiles.replace(temp, copy);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException notCopied) {
            throw new IOException(file + " is broken (" + problem + ") and could not be copied to "
                    + copy + " first, so it was left as it is: " + notCopied, notCopied);
        }
        logger.warn(file + " is broken (" + problem + "), so none of its settings could be carried "
                + "over by this save. The old file is kept as " + copy + ".");
    }

    /**
     * The keys currently in the file that this version does not interpret.
     *
     * <p>Given what was read for this very save. A file that could not be read or parsed yields
     * none, and is kept whole by {@link #keepBrokenFile} instead: refusing to save because the
     * <em>old</em> file was corrupt would leave the server unable to complete setup.
     */
    private Map<String, Object> unknownKeys(Map<String, Object> raw, boolean consoleReleased) {
        if (raw == null) {
            return Collections.emptyMap();
        }
        Map<String, Object> unknown = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            // A differently capitalised remoteCommands has been honoured above. Kept, it would go on
            // overruling the real key after the owner sets that back to true. The same goes for
            // disabledModules, once an admin has enabled console again.
            if (!KNOWN_KEYS.contains(entry.getKey())
                    && !KEY_REMOTE_COMMANDS.equalsIgnoreCase(entry.getKey())
                    && !(consoleReleased
                            && KEY_DISABLED_MODULES.equalsIgnoreCase(entry.getKey()))) {
                unknown.put(entry.getKey(), entry.getValue());
            }
        }
        if (!unknown.isEmpty()) {
            logger.debug("Preserving " + unknown.size() + " key(s) in " + file
                    + " that this version does not use");
        }
        return unknown;
    }

    private String readText() throws IOException {
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    /** The document's top-level keys, or {@code null} when it is empty or not a mapping. */
    private static Map<String, Object> parse(String text) {
        Object loaded = loader().load(text);
        if (!(loaded instanceof Map)) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) loaded).entrySet()) {
            if (entry.getKey() != null) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    /**
     * What is wrong and where, in fixed words. Nothing SnakeYAML says is repeated: its message quotes
     * the lines around the problem, its shorter "problem" can quote a value, and in this file one of
     * those is the token.
     */
    private static String parseProblem(Exception e) {
        if (!(e instanceof MarkedYAMLException)) {
            return "it is not valid YAML (" + e.getClass().getSimpleName() + ")";
        }
        MarkedYAMLException marked = (MarkedYAMLException) e;
        if (e instanceof ComposerException) {
            return "it uses a YAML alias or a second document, which this file cannot have"
                    + place(marked.getProblemMark());
        }
        if (e instanceof ConstructorException) {
            return "it uses a YAML tag, key or merge that cannot be read"
                    + place(marked.getProblemMark());
        }
        String broken = "it is not valid YAML, often a missing colon, a missing space after one, or "
                + "an unclosed quote or bracket";
        // Where the broken part starts, when the parser says: it only notices a line without a colon
        // once it is past it.
        return marked.getContextMark() != null
                ? broken + place(marked.getContextMark())
                : broken + place(marked.getProblemMark()) + ", or the line before it";
    }

    private static String place(Mark mark) {
        return mark == null
                ? "" : ", at line " + (mark.getLine() + 1) + ", column " + (mark.getColumn() + 1);
    }

    /**
     * A parser that cannot instantiate arbitrary classes.
     *
     * <p>{@code SafeConstructor} rather than the default: {@code bootstrap.yml} lives in a
     * directory a server operator's other plugins (and their FTP clients) can write to, and
     * SnakeYAML's default constructor will build any class the document names.
     */
    private static Yaml loader() {
        return new Yaml(new SafeConstructor(new LoaderOptions()));
    }

    private static Yaml dumper() {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        return new Yaml(options);
    }

    private ServerRole parseRole(String raw) {
        ServerRole parsed = ServerRole.parse(raw, null);
        if (parsed == null) {
            if (Strings.isNotBlank(raw)) {
                logger.warn("Unknown role '" + raw + "' in " + file + " — falling back to '"
                        + ServerRole.AUTO.wireName() + "'");
            }
            return ServerRole.AUTO;
        }
        return parsed;
    }

    private IdentityCheckPolicy parseIdentityCheck(String raw) {
        IdentityCheckPolicy parsed = IdentityCheckPolicy.parse(raw, null);
        if (parsed == null) {
            if (Strings.isNotBlank(raw)) {
                logger.warn("Unknown identityCheck '" + raw + "' in " + file + ", falling back to '"
                        + IdentityCheckPolicy.AUTO.wireName() + "'");
            }
            return IdentityCheckPolicy.AUTO;
        }
        return parsed;
    }

    /** Space-separated ids, from that form or from the YAML list an owner may well write instead. */
    private static String asModuleIds(Object value) {
        return asString(value).replaceAll("[\\[\\],\\s]+", " ").trim();
    }

    private static String asString(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * Reads a boolean the way a hand-edited config demands: SnakeYAML already turns {@code true} /
     * {@code yes} / {@code on} into a {@link Boolean}, but a quoted {@code "true"} arrives as a
     * String and would otherwise silently mean {@code false}.
     */
    private static boolean asBoolean(Object value) {
        if (value instanceof Boolean) {
            return ((Boolean) value).booleanValue();
        }
        if (value == null) {
            return false;
        }
        String text = String.valueOf(value).trim();
        return "true".equalsIgnoreCase(text) || "yes".equalsIgnoreCase(text) || "on".equalsIgnoreCase(text);
    }

    /**
     * A boolean whose <em>default is a parameter</em>, for a key whose sensible default is true.
     *
     * <p>{@link #asBoolean} answers {@code false} for a missing or unrecognised value, which is right
     * for a field that defaults off (debug) and wrong for one that defaults on (the update check). A
     * hand-edited {@code updatesCheckEnabled: maybe} must not silently disable update checks.
     */
    private static boolean asBooleanOr(Object value, boolean fallback) {
        if (value instanceof Boolean) {
            return ((Boolean) value).booleanValue();
        }
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value).trim();
        if ("true".equalsIgnoreCase(text) || "yes".equalsIgnoreCase(text) || "on".equalsIgnoreCase(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text) || "no".equalsIgnoreCase(text) || "off".equalsIgnoreCase(text)) {
            return false;
        }
        return fallback;
    }

    /**
     * A whole number, tolerating the quoted form a hand-edited YAML file often carries.
     *
     * <p>An unparseable value yields the default rather than throwing: a typo in a tuning knob must
     * not stop a server booting far enough to say what is wrong with its config.
     */
    private static long asLong(Object value, long fallback) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value == null) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException notANumber) {
            return fallback;
        }
    }
}
