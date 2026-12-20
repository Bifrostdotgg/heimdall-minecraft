package com.heimdall.module.punishments;

import com.heimdall.core.admin.PunishmentAdmin;
import com.heimdall.core.command.CommandCompleter;
import com.heimdall.core.command.CommandHandler;
import com.heimdall.core.command.CommandSource;
import com.heimdall.core.command.CommandSpec;
import com.heimdall.core.config.ServerRole;
import com.heimdall.core.http.ApiError;
import com.heimdall.core.http.HeimdallApi;
import com.heimdall.core.json.Envelope;
import com.heimdall.core.json.Payload;
import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.mirror.MirrorPolicy;
import com.heimdall.core.mirror.MirrorStore;
import com.heimdall.core.module.HeimdallModule;
import com.heimdall.core.module.ModuleContext;
import com.heimdall.core.pipeline.ChatMessage;
import com.heimdall.core.pipeline.CommandAttempt;
import com.heimdall.core.pipeline.LoginAttempt;
import com.heimdall.core.pipeline.Verdict;
import com.heimdall.core.platform.PlayerHandle;
import com.heimdall.core.punish.HiddenPunishments;
import com.heimdall.core.punish.PunishmentAnnouncement;
import com.heimdall.core.punish.PunishmentIp;
import com.heimdall.core.punish.PunishmentParser;
import com.heimdall.core.punish.PunishmentPermissions;
import com.heimdall.core.punish.PunishmentScreens;
import com.heimdall.core.punish.PunishmentView;
import com.heimdall.core.punish.SilenceDecision;
import com.heimdall.core.remoteconfig.ModuleConfig;
import com.heimdall.core.remoteconfig.ModuleConfigListener;
import com.heimdall.core.session.PlayerSessionListener;
import com.heimdall.core.text.Msg;
import com.heimdall.core.text.Template;
import com.heimdall.core.tunnel.Capabilities;
import com.heimdall.core.tunnel.TunnelBus;
import com.heimdall.core.tunnel.TunnelMessageHandler;
import com.heimdall.core.util.Registration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;

/**
 * Native punishments: local mirror, login/chat/command gates, /hd ban family, durable outage queue.
 *
 * <p>Chat announcements belong to the outermost instance a player is connected through: a
 * gatekeeper or standalone server announces, an enforcer backend never does. See
 * {@link #announcesHere(ServerRole)}.
 */
public final class HeimdallPunishmentsModule implements HeimdallModule, PunishmentAdmin {

    public static final String ID = "punishments";

    /** The id a punishment issued here carries until the bot has given it a real one. */
    static final String LOCAL_ID_PREFIX = "local-";

    /** The outbox operation that tells the bot a warn was shown. */
    static final String OP_DELIVERED = "delivered";

    /** The bot asking which other accounts have shared an address with a player. */
    static final String DUPEIP_QUERY = "dupeip.query";

    /** The reply to {@link #DUPEIP_QUERY}, correlated against the request's envelope id. */
    static final String DUPEIP_RESULT = "dupeip_result";

    /**
     * The most alts either caller will show, and the point past which {@code truncated} is set.
     *
     * <p>Fifty is a display bound, not a safety one - the safety is that a bound exists at all. See
     * {@link LastIpStore#altsOf} for why an unbounded answer here can be a guild's entire player
     * history: nothing prunes the last-address file, and on a gatekeeper whose backends do not
     * forward addresses every row shares one. Nobody reads the fiftieth name on a chat line or a
     * dashboard card, so the cut costs nothing a real operator wanted.
     */
    static final int DUPEIP_ALT_LIMIT = 50;

    /** How many recently-issued operation ids are remembered for echo suppression. */
    static final int ECHO_MEMORY = 256;

    /**
     * The durations tab completion offers once a target is present.
     *
     * <p>Seven entries, not the whole grammar. The parser takes anything from {@code 45s} to
     * {@code 2mo3d}; a completion list is for the lengths people actually pick, and one that tried
     * to be exhaustive would be a worse menu than typing.
     */
    static final List<String> DURATION_SUGGESTIONS = Collections.unmodifiableList(
            Arrays.asList("30m", "1h", "6h", "1d", "7d", "30d", "perm"));

    /** The two silence options, completed only for a sender allowed to use them. */
    private static final List<String> SILENCE_FLAGS = Collections.unmodifiableList(
            Arrays.asList("-s", "-p"));

    /**
     * The hidden option, completed only for a holder of {@link HiddenPunishments#PERMISSION}.
     *
     * <p>Its own list rather than an entry in {@link #SILENCE_FLAGS}, because the two are gated on
     * different nodes and neither implies the other: a moderator may be allowed to announce a
     * silent ban loudly without being allowed to keep one from the rest of the staff.
     */
    private static final List<String> HIDDEN_FLAGS = Collections.unmodifiableList(
            Arrays.asList("-h"));

    private static final LongSupplier SYSTEM_CLOCK = new LongSupplier() {
        @Override
        public long getAsLong() {
            return System.currentTimeMillis();
        }
    };

    private volatile ModuleContext context;
    private volatile MirrorStore<ActivePunishment> mirror;
    private volatile PunishmentOutbox outbox;
    private volatile LastIpStore lastIps;
    private volatile GeoCountryLookup geo;
    /** When a sync last succeeded, a 304 included, on {@link #clock}; 0 before one has. */
    private volatile long lastSyncAt;
    /**
     * The clock the mirror's policy and the sync throttle read. The system clock, except in a test
     * that has to move a day forward without waiting for it.
     */
    private volatile LongSupplier clock = SYSTEM_CLOCK;
    /**
     * Whether the bot last said a Heimdall proxy that shows warns is connected. Only a backend
     * reads it: false (the bot has not said, or is older than the field) leaves it showing warns
     * itself, as it always did.
     */
    private volatile boolean proxyShowsWarns;
    /**
     * Whether a full sync has answered since this module started. Until one has, the flag above
     * is only its default, and the restored ETag would get a 304 that never sets it, so the
     * first pull goes without one.
     */
    private volatile boolean syncedSinceStart;
    /**
     * Operation ids this server issued itself, newest last, capped at {@value #ECHO_MEMORY}.
     *
     * <p>The bot excludes the issuing server from its {@code punish.apply} fanout, but it can only
     * do that when it knows which server issued the punishment - and on the paths where the origin
     * cannot be resolved it sends the frame to everybody, including us. We have already applied it
     * and already announced it, so the echo is one redundant apply and, without this, a second
     * chat line saying the same player was banned twice.
     *
     * <p>Only the announcement is skipped. The mirror write is idempotent and still happens,
     * because the echo may carry the server-side id and expiry that the local row was invented
     * without.
     *
     * <p>A bounded, ordered set rather than a cache with expiry: the echo arrives within a round
     * trip of the issue, so a few hundred entries is minutes of the busiest moderation any server
     * has, and nothing here is worth a scheduled sweep. Overflow drops the oldest, which is the
     * one whose echo has certainly already been and gone.
     */
    private final Set<String> locallyIssued = Collections.synchronizedSet(
            new LinkedHashSet<String>());

    /**
     * Every player name this instance can complete, kept current rather than looked up.
     *
     * <p>Populated from three places, each of which knows something the others do not: the online
     * roster (who is here), the last-address file (everyone this gatekeeper or standalone server
     * has ever seen, and an enforcer backend has none), and the punishment mirror (everyone with
     * an active punishment, wherever they were punished from). See {@link KnownNames} for why it
     * is an index rather than a question asked at completion time.
     */
    private final KnownNames names = new KnownNames();

    private final AtomicBoolean flushing = new AtomicBoolean();
    private final AtomicBoolean flushAgain = new AtomicBoolean();
    private final List<Registration> aliasBinds = new CopyOnWriteArrayList<Registration>();
    /**
     * Per player, the ids of the mute whose full screen this server has shown them this session.
     * A set because one mute has two ids here: its {@code local-<opId>} stand-in and the bot's,
     * and a sync or replay can put either back in the mirror. See {@link #muteNotice}.
     */
    private final Map<UUID, Set<String>> muteScreenShown = new ConcurrentHashMap<UUID, Set<String>>();
    private final MutedChatAlerts mutedChatAlerts = new MutedChatAlerts();
    private final FrozenPlayers frozen = new FrozenPlayers();

    /**
     * The enabled instance, or {@code null}.
     *
     * <p><strong>Public because two callers can only reach this module reflectively, and
     * {@code Field#get} needs a public field on a public class.</strong> Those two are
     * {@code BukkitPunishmentGuard} (in {@code :platform-bukkit}, which must not compile against a
     * feature module) and {@code OffendCommand}'s {@code nativeReplaceActive} (in
     * {@code :module-offenses}, which must not depend on a sibling module). Both were silently
     * dead while this field was package-private: {@code getField} sees only public members, so the
     * freeze and muted-sign guards never fired and {@code /offend} always reported the dispatch
     * path. Narrowing it again re-breaks them without a compiler error, which is why the reason is
     * written here rather than left to a reviewer to reconstruct.
     *
     * <p>The admin command tree does <em>not</em> use this. It goes through {@link PunishmentAdmin},
     * which the compiler checks - see that interface for what the reflective version cost.
     */
    public static volatile HeimdallPunishmentsModule INSTANCE;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Set<String> capabilities() {
        // Both, always. PUNISH_PREVIEW is a build capability, not a module of its own: it tells the
        // bot this client can preview an import, which an older one would run for real.
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
                Capabilities.PUNISHMENTS, Capabilities.PUNISH_PREVIEW)));
    }

    @Override
    public Set<ServerRole> roles() {
        return Collections.emptySet();
    }

    @Override
    public void enable(ModuleContext context) {
        this.context = context;
        INSTANCE = this;
        this.mirror = MirrorStore.builder(
                context.logger(),
                context.platform().dataDirectory().resolve("punishments-mirror.json"),
                ActivePunishment.class)
                // No timed expiry. A stale copy of a ban list fails closed: the worst it does is
                // keep a lifted ban in force until the next sync says otherwise, which a revoke
                // frame or a full pull corrects. Expiring it on a timer, as the whitelist does,
                // fails open instead, and did: a day after the last change to the ban list every
                // entry ran out on a proxy that never restarts, and banned players got in. Rows
                // leave through a reconcile or a revoke; one past its own expiresAt is ignored by
                // every read until the next full pull drops it.
                //
                // The window is still written as 24 hours, so a file read by an older version
                // after a downgrade holds what that version expects rather than an hour.
                .policy(MirrorPolicy.builder()
                        .noTimedExpiry()
                        .windowMs(TimeUnit.HOURS.toMillis(24))
                        .maxExtensionMs(TimeUnit.HOURS.toMillis(24))
                        .saveDebounceMs(500)
                        .clock(clock)
                        .build())
                .scheduler(context.executors().scheduler())
                .open();
        this.outbox = new PunishmentOutbox(
                context.logger(),
                context.platform().dataDirectory().resolve("punishments-outbox.json"));
        ServerRole role = context.platform().role();
        if (role == ServerRole.GATEKEEPER || role == ServerRole.STANDALONE) {
            this.lastIps = new LastIpStore(
                    context.logger(),
                    context.platform().dataDirectory().resolve("punishments-last-ip.json"));
        }
        this.geo = new GeoCountryLookup(context.logger(), context.platform().dataDirectory());

        context.interceptLogin(this::onLogin, 50);
        boolean backend = role == ServerRole.ENFORCER || role == ServerRole.STANDALONE;
        if (backend) {
            context.interceptChat(this::onChat, 50);
            context.interceptCommand(this::onCommand, 50);
        }
        context.onPlayerJoin(new PlayerSessionListener() {
            @Override
            public void onPlayerSession(PlayerHandle player, long timestampMs) {
                names.joined(player.name());
                notifyWarn(player);
                // Back within the grace period: the logout ban waiting on them does not fire.
                frozen.cancel(player.uuid());
                notifyFrozen(player);
            }
        });
        context.onPlayerQuit(new PlayerSessionListener() {
            @Override
            public void onPlayerSession(PlayerHandle player, long timestampMs) {
                names.quit(player.name());
                // Each session shows the full mute screen once, with its reason and appeal link.
                muteScreenShown.remove(player.uuid());
                mutedChatAlerts.forget(player.uuid());
                frozenLoggedOut(player);
            }
        });
        seedKnownNames();
        context.tunnel().subscribe("punish.apply", applyHandler());
        context.tunnel().subscribe("punish.revoke", revokeHandler());
        context.tunnel().subscribe("punish.import", importHandler());
        context.tunnel().subscribe("punish.delivered", deliveredHandler());
        context.tunnel().subscribe(DUPEIP_QUERY, dupeipHandler(context.tunnel(), context.logger()));
        context.onConfigChanged(new ModuleConfigListener() {
            @Override
            public void onModuleConfigChanged(String moduleId, ModuleConfig previous, ModuleConfig current) {
                ModuleContext ctx = HeimdallPunishmentsModule.this.context;
                if (ctx == null) return;
                ctx.platform().mainThread().execute(new Runnable() {
                    @Override
                    public void run() {
                        rebindAliases();
                    }
                });
            }
        });
        context.scheduleRepeating(new Runnable() {
            @Override
            public void run() {
                ModuleContext ctx = HeimdallPunishmentsModule.this.context;
                if (ctx == null) return;
                ctx.executors().io().execute(new Runnable() {
                    @Override
                    public void run() {
                        flushQueue();
                        LastIpStore ips = lastIps;
                        if (ips != null) {
                            ips.flush();
                        }
                    }
                });
            }
        }, 2_000, 5_000);
        if (backend) {
            context.scheduleRepeating(new Runnable() {
                @Override
                public void run() {
                    remindFrozen();
                }
            }, FrozenPlayers.REMINDER_PERIOD_MS, FrozenPlayers.REMINDER_PERIOD_MS);
        }
        context.scheduleRepeating(new Runnable() {
            @Override
            public void run() {
                ModuleContext ctx = HeimdallPunishmentsModule.this.context;
                if (ctx == null) return;
                ctx.executors().io().execute(new Runnable() {
                    @Override
                    public void run() {
                        sync(false);
                    }
                });
            }
        }, 5_000, TimeUnit.MINUTES.toMillis(5));
        rebindAliases();
        context.executors().io().execute(new Runnable() {
            @Override
            public void run() {
                flushQueue();
                sync(true);
            }
        });
        LiteBansSupport.tryHook(this, context);
    }

    @Override
    public void disable() {
        if (lastIps != null) {
            lastIps.flush();
            lastIps = null;
        }
        if (mirror != null) {
            try {
                mirror.close();
            } catch (Exception e) {
                if (context != null) {
                    context.logger().error("closing punishment mirror", e);
                }
            }
            mirror = null;
        }
        LiteBansSupport.unhook();
        aliasBinds.clear();
        muteScreenShown.clear();
        mutedChatAlerts.clear();
        frozen.clear();
        geo = null;
        outbox = null;
        if (INSTANCE == this) INSTANCE = null;
        context = null;
    }

    /**
     * Root {@code /ban} family is replace-mode only. Hook mode must not steal LiteBans' verbs.
     * Re-run when {@code config.push} flips {@code rootAliases} or {@code mode}.
     */
    private void rebindAliases() {
        ModuleContext ctx = this.context;
        if (ctx == null) return;
        for (int i = 0; i < aliasBinds.size(); i++) {
            aliasBinds.get(i).close();
        }
        aliasBinds.clear();
        PunishmentSettings settings = PunishmentSettings.from(ctx.config());
        if (!settings.replaceMode() || !settings.rootAliases) {
            return;
        }
        ServerRole role = ctx.platform().role();
        boolean proxy = role == ServerRole.GATEKEEPER || role == ServerRole.STANDALONE;
        boolean backend = role == ServerRole.ENFORCER || role == ServerRole.STANDALONE;
        if (proxy) {
            bind(ctx, "ban", "ban");
            bind(ctx, "tempban", "tempban");
            bind(ctx, "ipban", "ipban");
            bind(ctx, "unban", "unban");
            bind(ctx, "unbanip", "unbanip");
            bind(ctx, "kick", "kick");
            bind(ctx, "warn", "warn");
            bind(ctx, "unwarn", "unwarn");
            bind(ctx, "history", "history");
            bind(ctx, "staffhistory", "staffhistory");
            bind(ctx, "banlist", "banlist");
            bind(ctx, "dupeip", "dupeip");
            bind(ctx, "iphistory", "iphistory");
            bind(ctx, "rollback", "rollback");
        }
        if (backend) {
            bind(ctx, "mute", "mute");
            bind(ctx, "tempmute", "tempmute");
            bind(ctx, "unmute", "unmute");
            bind(ctx, "freeze", "freeze");
            bind(ctx, "unfreeze", "unfreeze");
        }
    }

    /**
     * Registers one root alias, gated on the node {@link PunishmentPermissions} gives its verb, the
     * same node {@code /hd <verb>} accepts. Looked up here rather than passed in, so no call site
     * can pair a verb with another verb's node.
     */
    private void bind(ModuleContext context, final String name, final String type) {
        Registration handle = context.registerCommand(CommandSpec.named(name)
                .permission(PunishmentPermissions.nodeFor(type))
                .usage(usage(name))
                .description("Heimdall punishment")
                .handler(new CommandHandler() {
                    @Override
                    public void execute(CommandSource source, List<String> args) {
                        onStaffCommand(source, type, args);
                    }
                })
                // The same completer the /hd tree gets, so /ban and /hd ban cannot suggest
                // different things. The tree filters a subcommand's answer by prefix on its way
                // out; here there is nothing between the module and the platform, which is why
                // complete() filters its own answer rather than leaving that to a caller.
                .completer(new CommandCompleter() {
                    @Override
                    public List<String> complete(CommandSource source, List<String> args) {
                        return HeimdallPunishmentsModule.this.complete(source, type, args);
                    }
                })
                .build());
        aliasBinds.add(handle);
    }

    /**
     * Fills the completion index from everything already on disk or in memory at enable time.
     *
     * <p>Without this a freshly started server completes nothing until somebody joins, which is
     * precisely when a moderator wants to ban the player who just left.
     *
     * <p>The roster read is wrapped because {@code onlinePlayers()} is allowed to throw rather
     * than claim the server is empty, and enable runs on whatever thread a config push landed on.
     * An index that starts one join behind is a worse tab completion for a minute; an exception
     * here is a module that failed to enable.
     */
    private void seedKnownNames() {
        ModuleContext ctx = this.context;
        if (ctx == null) return;
        LastIpStore ips = this.lastIps;
        if (ips != null) {
            names.rememberAll(ips.allNames());
        }
        rememberMirrorNames();
        try {
            for (PlayerHandle player : ctx.platform().players().onlinePlayers()) {
                names.joined(player.name());
            }
        } catch (RuntimeException raced) {
            ctx.logger().debug(() -> "could not read the online list to seed name completion: "
                    + raced);
        }
    }

    /**
     * Adds every punished player the mirror knows about, and rebuilds the revoke-candidacy index.
     *
     * <p>Called after a sync reconciles, whose answer is authoritative for the whole mirror - so
     * the index is rebuilt from scratch and swapped in rather than patched row by row. This is the
     * one place that walks every key, and it runs on a sync rather than on a keystroke.
     *
     * <p>A punishment that lands during the walk writes into the index this is about to replace
     * and is lost from the completion set until the next event for that player or the next sync.
     * Deliberate: see the {@code punished} field on {@link KnownNames}.
     */
    private void rememberMirrorNames() {
        MirrorStore<ActivePunishment> store = this.mirror;
        if (store == null) return;
        KnownNames.Index rebuilt = KnownNames.index();
        for (String key : store.keys()) {
            ActivePunishment p = store.get(key);
            if (p == null) continue;
            names.remember(p.targetName);
            String family = revokeFamily(p.type);
            if (family == null || p.targetName == null) continue;
            Long ends = p.expiresAtMillis();
            if (ends != null && ends.longValue() <= System.currentTimeMillis()) continue;
            long endsAt = ends == null ? KnownNames.NEVER : ends.longValue();
            rebuilt.add(family, p.targetName, endsAt);
            // A hidden row lands in the full family only, so completion for a reader without the
            // node never offers a name whose only punishment they may not know about.
            if (!p.hidden) {
                rebuilt.add(KnownNames.visible(family), p.targetName, endsAt);
            }
        }
        names.install(rebuilt);
    }

    /** Whether this module is enabled right now - {@link PunishmentAdmin}'s half of the contract. */
    @Override
    public boolean isAvailable() {
        return context != null;
    }

    /**
     * Tab completion for every punishment verb, on {@code /hd}, on {@code /hdp} and on the root
     * aliases alike.
     *
     * <h2>Position is counted in non-flag tokens</h2>
     *
     * <p>{@code -s}, {@code -p} and {@code -h} are accepted anywhere, so "the target" cannot be
     * "the first argument" - {@code /ban -s Ste} with a tab after it is still completing a name.
     * The flags
     * are dropped and the remaining words counted, which is the same rule
     * {@link com.heimdall.core.punish.PunishmentParser} applies when the command actually runs. A
     * completer that disagreed with the parser about which word is the target would suggest names
     * into the reason.
     *
     * <h2>What is offered where</h2>
     *
     * <ul>
     *   <li>A word starting with {@code -} completes the flags, and each one only where it would
     *       actually be accepted - by node and by verb both. {@code -s} and {@code -p} need the
     *       silence override and work on issue and revoke verbs alike; {@code -h} needs
     *       {@link HiddenPunishments#PERMISSION} and is issue-only, because a revoke reads hidden
     *       off the row it lifts. A lookup takes no flags. Offering one the command will then
     *       refuse is a worse answer than offering nothing.
     *   <li>The target position completes names. For {@code unban}, {@code unmute} and
     *       {@code unwarn} only players with an active punishment of that family, because a name
     *       with nothing to lift is never the answer.
     *   <li>After the target, while no duration has been typed and the verb takes one, a short
     *       duration vocabulary.
     *   <li>Inside the reason, nothing. There is no vocabulary for free text, and suggesting
     *       player names there is how a name ends up in the reason of a ban on somebody else.
     * </ul>
     */
    @Override
    public List<String> complete(CommandSource source, String verb, List<String> args) {
        if (context == null || args == null) {
            return Collections.emptyList();
        }
        // An empty list is the target position with nothing typed yet, not "no completion". Bukkit
        // supplies a trailing "" for the word being typed and the /hd tree does too, but that is a
        // convention of two callers rather than a guarantee of the interface, and a completer that
        // returned nothing for an empty list offered nothing at all on whichever one stopped.
        String partial = args.isEmpty() ? "" : args.get(args.size() - 1);
        if (partial == null) partial = "";
        if (partial.startsWith("-")) {
            return flagSuggestions(source, verb, partial);
        }
        if ("banlist".equals(verb)) {
            return Collections.emptyList();
        }
        int typedBefore = 0;
        boolean durationTyped = false;
        for (int i = 0; i < args.size() - 1; i++) {
            String token = args.get(i) == null ? "" : args.get(i).trim();
            if (token.isEmpty() || isFlag(token)) continue;
            typedBefore++;
            if (typedBefore > 1 && PunishmentParser.looksLikeDuration(token)) {
                durationTyped = true;
            }
        }
        if (typedBefore == 0) {
            return names.matching(partial, COMPLETION_LIMIT, targetFilter(verb, source));
        }
        if (durationTyped || !takesDuration(verb)) {
            return Collections.emptyList();
        }
        return prefixed(DURATION_SUGGESTIONS, partial);
    }

    /**
     * Whether a token is one of the options rather than a word of the command.
     *
     * <p>Every spelling {@link com.heimdall.core.punish.PunishmentParser#flags} strips, and for
     * the reason in the completion javadoc: a flag this did not recognise would be counted as the
     * target, so {@code /ban -h Ste} with a tab after it would offer durations instead of names
     * while the parser went on treating {@code Ste} as the target.
     */
    private static boolean isFlag(String token) {
        return "-s".equalsIgnoreCase(token)
                || "-p".equalsIgnoreCase(token)
                || "-h".equalsIgnoreCase(token)
                || token.toLowerCase(Locale.ROOT).startsWith("--sender=");
    }

    /**
     * The flags this sender may use <em>on this verb</em>, which is two questions rather than one.
     *
     * <p><strong>The node is not the whole answer.</strong> A holder of
     * {@link HiddenPunishments#PERMISSION} may use {@code -h}, but not on {@code /unban}: whether
     * lifting a punishment is hidden is a fact about the row being lifted, and
     * {@link #onStaffCommand} refuses the flag there in one sentence. Offering it anyway is the
     * same lie as offering {@code -s} to somebody without the silence override - a suggestion the
     * command then rejects - and it is worse here, because the sender does hold the node and has
     * no reason to read the refusal as anything but a bug.
     *
     * <p>A lookup takes no flags at all. {@code /history}, {@code /banlist}, {@code /staffhistory},
     * {@code /dupeip} and {@code /iphistory} read; none of {@code -s}, {@code -p} or {@code -h}
     * means anything to a read, and {@link #lookup} drops them on the floor.
     *
     * <p>{@code -s} and {@code -p} <em>do</em> survive on a revoke verb, because the revoke path
     * honours them: they override the silence the lifted row defaults to. Only {@code -h} is the
     * issue-only one.
     */
    private static List<String> flagSuggestions(CommandSource source, String verb, String partial) {
        if (isLookup(verb)) {
            return Collections.emptyList();
        }
        List<String> offered = new ArrayList<String>();
        if (mayOverrideSilence(source)) {
            offered.addAll(SILENCE_FLAGS);
        }
        if (maySeeHidden(source) && !isRevokeVerb(verb)) {
            offered.addAll(HIDDEN_FLAGS);
        }
        if (offered.isEmpty()) {
            return Collections.emptyList();
        }
        return prefixed(offered, partial);
    }

    /**
     * The verbs that lift a punishment rather than issue one.
     *
     * <p>The same four {@link #onStaffCommand} routes down the revoke path, written once so the
     * completer and the command cannot disagree about which verbs refuse {@code -h}.
     * {@link #revokeFamily} is the wrong question: it answers {@code null} for {@code rollback},
     * which is a revoke verb, and answers {@code "ban"} for {@code ban}, which is not.
     */
    static boolean isRevokeVerb(String verb) {
        return "unban".equals(verb) || "unbanip".equals(verb) || "unmute".equals(verb)
                || "unwarn".equals(verb) || "unfreeze".equals(verb) || "rollback".equals(verb);
    }

    /**
     * The two verbs that work in hook mode as well as replace mode.
     *
     * <p>LiteBans has no freeze, so in hook mode there is nothing for Heimdall to defer to and
     * nobody else to enforce one. Every other issue and revoke verb stays replace-only, because
     * in hook mode LiteBans owns them.
     */
    static boolean isFreezeVerb(String verb) {
        return "freeze".equals(verb) || "unfreeze".equals(verb);
    }

    /**
     * Verbs that read a duration out of their arguments.
     *
     * <p>A revoke and a lookup do not, and neither do {@code kick} and {@code warn}: they are
     * events rather than states, and the bot's {@code TIMED_PUNISHMENT_TYPES} is {@code ban},
     * {@code ipban} and {@code mute} for the same reason. {@code warn} used to be in this list, so
     * completion offered {@code 30m} and {@code perm} after a warn target and the parser then took
     * the word out of the reason; the bot dropped the length on arrival and said so in its own log
     * and nowhere the moderator could see. Offering a thing and discarding it is worse than not
     * offering it.
     */
    private static boolean takesDuration(String verb) {
        return "ban".equals(verb) || "tempban".equals(verb) || "ipban".equals(verb)
                || "mute".equals(verb) || "tempmute".equals(verb);
    }

    /**
     * The one-line usage for a verb, built from the same table the parser and the completer read.
     *
     * <p>Rather than a constant with {@code [duration]} in it, which is how {@code /warn} came to
     * advertise a length it does not have on the root aliases while the {@code /hd} tree's own
     * table said otherwise. One answer, so the two cannot disagree again.
     */
    private static String usage(String verb) {
        if ("unbanip".equals(verb)) {
            return "/unbanip <player|address> [reason]";
        }
        if (!takesDuration(verb)) {
            return "/" + verb + " <player> [reason]";
        }
        boolean required = "tempban".equals(verb) || "tempmute".equals(verb);
        return "/" + verb + " <player> " + (required ? "<duration>" : "[duration]") + " [reason]";
    }

    /**
     * The names a revoke verb may complete, or {@code null} when every known name is fair game.
     *
     * <p>Lower-cased, because {@link KnownNames} matches that way and a moderator typing
     * {@code steve} means Steve.
     *
     * <p><strong>A question, not a list.</strong> This used to walk every key in the punishment
     * mirror and do a {@code get} per key - on every tab press, for every revoke verb, on the main
     * server thread on the Bukkit family. The answer is now a predicate over an index
     * {@link KnownNames} maintains at the moments a punishment lands or is lifted, which are the
     * same moments the names themselves are recorded, and it is asked only of the names the prefix
     * scan reaches. Materialising the family instead would have swapped a scan of every mirror key
     * for an allocation the size of every active punishment, still per keystroke, to answer at
     * most {@link PunishmentAdmin#COMPLETION_LIMIT} questions of it.
     */
    private Predicate<String> targetFilter(String verb, CommandSource source) {
        String family = revokeFamily(verb);
        if (family == null || !verb.startsWith("un")) {
            // Only the three revoke verbs filter. An issue verb takes anybody, and rollback takes
            // whoever has anything at all, which is what "every known name" already means.
            return null;
        }
        // A reader without the hidden node reads the visible half of the family. Offering a name
        // whose only ban is hidden discloses the ban, and submitRevoke would then refuse the
        // command it had just suggested. See KnownNames#visible.
        String read = maySeeHidden(source) ? family : KnownNames.visible(family);
        return names.withActive(read, System.currentTimeMillis());
    }

    /**
     * The revoke family a punishment type or a revoke verb belongs to, or {@code null}.
     *
     * <p>Both spellings in one table, because the two sides of this question are asked in
     * different vocabularies: a moderator types {@code unban}, while an apply frame and a mirror
     * row name the type ({@code ban}, {@code ipban}). A {@code kick}, a {@code geo} or a
     * {@code subnet} has no revoke verb that names a player and belongs to no family.
     */
    static String revokeFamily(String typeOrVerb) {
        if ("ban".equals(typeOrVerb) || "ipban".equals(typeOrVerb) || "unban".equals(typeOrVerb)) {
            return "ban";
        }
        if ("mute".equals(typeOrVerb) || "unmute".equals(typeOrVerb)) {
            return "mute";
        }
        if ("warn".equals(typeOrVerb) || "unwarn".equals(typeOrVerb)) {
            return "warn";
        }
        if ("freeze".equals(typeOrVerb) || "unfreeze".equals(typeOrVerb)) {
            return "freeze";
        }
        return null;
    }

    /** The mirror types one family covers. */
    private static String[] familyTypes(String family) {
        if ("ban".equals(family)) return new String[] {"ban", "ipban"};
        if ("mute".equals(family)) return new String[] {"mute"};
        if ("warn".equals(family)) return new String[] {"warn"};
        if ("freeze".equals(family)) return new String[] {"freeze"};
        return new String[0];
    }

    /**
     * Recomputes one player's candidacy for one revoke family, from the mirror.
     *
     * <p>Called wherever a punishment lands or is lifted, which is a handful of times per
     * punishment rather than once per keystroke - so this side may read the mirror, and the
     * completion side may not. Recomputed rather than incremented and decremented because a family
     * can hold two rows at once: {@code /unban} lifts a ban and an ipban together, and a player
     * with one of each still has something to lift after the first goes.
     */
    private void refreshRevokeCandidacy(String family, String uuid, String name) {
        if (family == null || uuid == null || name == null || name.isEmpty()) return;
        List<ActivePunishment> live = activeOf(uuid, familyTypes(family));
        long latest = 0L;
        long latestVisible = 0L;
        for (int i = 0; i < live.size(); i++) {
            ActivePunishment row = live.get(i);
            Long ends = row.expiresAtMillis();
            long endsAt = ends == null ? KnownNames.NEVER : ends.longValue();
            if (endsAt > latest) {
                latest = endsAt;
            }
            // The visible half counts only the rows an ordinary reader is allowed to know about,
            // so a player whose one ban is hidden is a candidate for a node holder and for nobody
            // else. See KnownNames#visible.
            if (!row.hidden && endsAt > latestVisible) {
                latestVisible = endsAt;
            }
        }
        write(family, name, latest);
        write(KnownNames.visible(family), name, latestVisible);
    }

    /** One family key, set to the latest end or cleared when nothing is left in it. */
    private void write(String familyKey, String name, long latestEnd) {
        if (latestEnd <= 0L) {
            names.unpunished(familyKey, name);
        } else {
            names.punished(familyKey, name, latestEnd);
        }
    }

    private static List<String> prefixed(List<String> candidates, String partial) {
        String needle = partial.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < candidates.size(); i++) {
            String candidate = candidates.get(i);
            if (candidate.toLowerCase(Locale.ROOT).startsWith(needle)) {
                out.add(candidate);
            }
        }
        return out;
    }

    @Override
    public void onStaffCommand(CommandSource source, String type, List<String> args) {
        ModuleContext ctx = this.context;
        if (ctx == null) return;
        PunishmentSettings settings = PunishmentSettings.from(ctx.config());
        if ("import".equals(type)) {
            runImportCommand(source, ctx, args);
            return;
        }
        if (isLookup(type)) {
            lookup(source, type, args);
            return;
        }
        if (!settings.replaceMode() && !(isFreezeVerb(type) && settings.hookMode())) {
            source.sendMessage(Msg.legacy("§eNative punishments are not in replace mode. "
                    + "Use LiteBans or switch mode in the dashboard."));
            return;
        }
        if (isRevokeVerb(type)) {
            // flags() rather than parse(): a revoke takes no duration, and parse would read the
            // "3d" in "/unban Steve 3d ban evasion" as one and drop it out of the reason.
            PunishmentParser.Flags options = PunishmentParser.flags(args);
            if (options.rest.isEmpty()) {
                source.sendMessage(Msg.legacy("§cUsage: " + usage(type)));
                return;
            }
            // Rejected rather than ignored, and rejected before the silence it implies can be read.
            // There is nothing for -h to mean here: whether lifting a punishment is hidden is a
            // fact about the row being lifted. Letting the flag through would silently mean -s, and
            // could then refuse the command for a silence override the sender never asked for.
            if (options.hidden) {
                source.sendMessage(Msg.legacy(
                        "§c-h only applies when issuing a punishment."));
                return;
            }
            // The flags travel rather than being resolved here: a revoke's default is the
            // silence of the row it lifts, and which row that is is not known until the target
            // has been resolved and matched. See submitRevoke.
            String reason = options.rest.size() > 1 ? join(options.rest, 1) : "";
            revoke(source, type, options.rest.get(0), reason, options.silent, options.publicFlag);
            return;
        }
        PunishmentParser.Parsed parsed;
        try {
            parsed = PunishmentParser.parse(args);
        } catch (IllegalArgumentException e) {
            source.sendMessage(Msg.legacy("§cUsage: " + usage(type)));
            return;
        }
        if (!takesDuration(type) && parsed.durationToken != null) {
            // Refused rather than ignored. The parser takes the first whole duration token after
            // the target whatever the verb is, so on a verb with no length the word was silently
            // removed from the reason and the bot then dropped the length on arrival, logging it
            // where only an operator reading the bot's console would ever see. A moderator who
            // typed a length meant something by it, and the two honest answers are to apply it or
            // to say it cannot be.
            source.sendMessage(Msg.legacy("§cA " + type + " has no length. Put §f"
                    + parsed.durationToken + "§c in the reason or drop it."));
            return;
        }
        if (("tempban".equals(type) || "tempmute".equals(type)) && parsed.durationSeconds == null) {
            source.sendMessage(Msg.legacy("§cA duration is required for /" + type + "."));
            return;
        }
        if (parsed.durationSeconds != null
                && parsed.durationSeconds.longValue() > PunishmentParser.MAX_ISSUE_SECONDS) {
            // Refused here rather than clamped, and refused before anything is written or sent:
            // the same ceiling the slash command and the dashboard form apply, so a moderator
            // cannot get a length from one surface that another would have rejected.
            source.sendMessage(Msg.legacy("§cThe longest punishment that can be issued is "
                    + PunishmentParser.MAX_ISSUE_YEARS + " years. Use §fperm§c for one that "
                    + "never ends."));
            return;
        }
        String issueType = type;
        if ("tempban".equals(type)) issueType = "ban";
        if ("tempmute".equals(type)) issueType = "mute";
        if (parsed.hidden && !source.hasPermission(HiddenPunishments.PERMISSION)) {
            source.sendMessage(Msg.legacy("§c" + HiddenPunishments.REFUSAL_MESSAGE));
            return;
        }
        // Hidden takes the silence decision out of play rather than feeding a forced -s into it.
        // Hidden implies silent, and the hidden node alone grants the stronger act, so running the
        // implied silence through SilenceDecision would refuse a permitted sender for lacking the
        // weaker node - and refuse them after they had already been allowed to hide the row.
        if ("freeze".equals(issueType) && source.isPlayer()
                && parsed.target.equalsIgnoreCase(source.name())) {
            // Their own commands would be blocked, /unfreeze included, so only somebody else
            // could ever let them go.
            source.sendMessage(Msg.legacy("§cYou cannot freeze yourself."));
            return;
        }
        boolean silent;
        if (parsed.hidden || "freeze".equals(issueType)) {
            // A freeze is announced to staff alone whatever was asked, so -s and -p have nothing
            // to decide, and refusing one for a missing override would refuse a freeze the
            // sender is allowed to issue.
            silent = true;
        } else {
            SilenceDecision decision = silence(source, parsed.silent, parsed.publicFlag, settings);
            if (decision.refused()) {
                source.sendMessage(Msg.legacy("§c" + SilenceDecision.REFUSAL_MESSAGE));
                return;
            }
            silent = decision.silent();
        }
        issue(source, issueType, parsed, silent, parsed.hidden);
    }

    /**
     * Resolves {@code -s}/{@code -p} against the guild default and the sender's permission.
     *
     * <p>The permission is read here rather than inside {@link SilenceDecision} so the decision
     * stays a pure function of four booleans, which is what makes its table of cases testable
     * without a server.
     */
    private static SilenceDecision silence(CommandSource source, boolean silentFlag,
            boolean publicFlag, PunishmentSettings settings) {
        return SilenceDecision.decide(silentFlag, publicFlag, settings.silentByDefault,
                mayOverrideSilence(source));
    }

    /**
     * Whether this sender may depart from whatever the silence default is.
     *
     * <p>One place, so the issue path and the revoke path cannot answer differently, and so the
     * admin implication is not written twice and then corrected once.
     */
    private static boolean mayOverrideSilence(CommandSource source) {
        return SilenceDecision.mayOverride(
                source.hasPermission(SilenceDecision.OVERRIDE_PERMISSION),
                source.hasPermission(SilenceDecision.ADMIN_PERMISSION));
    }

    /**
     * Whether this reader is allowed to see hidden punishments at all.
     *
     * <p>One place, so the mirror-backed lookups and the bot-backed ones cannot disagree about who
     * a hidden row exists for. Both halves need it: {@code /banlist} and the offline fallbacks read
     * the local mirror, while {@code /history} and {@code /staffhistory} ask the bot, and the same
     * answer has to gate the filter here and the {@code includeHidden} parameter there.
     */
    private static boolean maySeeHidden(CommandSource source) {
        return source != null && source.hasPermission(HiddenPunishments.PERMISSION);
    }

    private static boolean isLookup(String type) {
        return "history".equals(type) || "banlist".equals(type) || "staffhistory".equals(type)
                || "dupeip".equals(type) || "iphistory".equals(type);
    }

    private void issue(final CommandSource source, final String type, final PunishmentParser.Parsed parsed,
            final boolean silent, final boolean hidden) {
        final ModuleContext ctx = this.context;
        final PlayerHandle online = ctx.platform().players().byName(parsed.target).orElse(null);
        if (online != null) {
            submitIssue(source, type, online.uuid().toString(), online.name(), parsed, silent, hidden);
            return;
        }
        LastIpStore.PlayerIps seen = lastIps == null ? null : lastIps.byName(parsed.target);
        if (seen != null) {
            submitIssue(source, type, seen.uuid, seen.name, parsed, silent, hidden);
            return;
        }
        source.sendMessage(Msg.legacy("§eResolving §f" + parsed.target + "§e..."));
        ctx.api().resolveName(parsed.target).whenComplete((resolved, failure) -> {
            if (failure != null || resolved == null) {
                source.sendMessage(Msg.legacy("§cCould not resolve §f" + parsed.target
                        + "§c. Offline never-seen names need the bot."));
                return;
            }
            submitIssue(source, type, resolved.uuid(), resolved.username(), parsed, silent, hidden);
        });
    }

    /**
     * Files an issued punishment, applies it locally and announces it.
     *
     * <p>Package-private rather than private so a test can call it with the module already
     * disabled, which is the one condition the guard below exists for and the one an end-to-end
     * test cannot stage: the NPE it prevents happens inside a {@code whenComplete} callback, where
     * nothing observes it.
     */
    void submitIssue(CommandSource source, String type, String uuid, String name,
            PunishmentParser.Parsed parsed, boolean silent, boolean hidden) {
        ModuleContext ctx = this.context;
        // Reached from inside the resolveName future as well as synchronously, so the module can
        // be disabled between the command and this. Every other context read in this file guards;
        // these two did not, and a config push that turned the module off mid-resolve threw inside
        // a CompletableFuture, where the exception is swallowed and the moderator is told nothing.
        if (ctx == null) return;
        PunishmentSettings settings = PunishmentSettings.from(ctx.config());
        String ipDigest = null;
        if ("ipban".equals(type)) {
            String ip = lastIpOf(uuid);
            if (ip == null || ip.isEmpty()) {
                source.sendMessage(Msg.legacy("§cNo last address for §f" + name
                        + "§c. IP bans are issued from the proxy or a standalone server "
                        + "after that player has connected."));
                return;
            }
            if (settings.ipSalt.isEmpty()) {
                source.sendMessage(Msg.legacy("§cIP salt has not been pushed yet. Wait for config."));
                return;
            }
            ipDigest = PunishmentIp.hash(ip, settings.ipSalt);
        }
        long now = System.currentTimeMillis();
        String opId = UUID.randomUUID().toString();
        // Before anything is sent, so an echo cannot outrun the record of what caused it.
        rememberIssued(opId);
        ActivePunishment local = new ActivePunishment();
        local.id = LOCAL_ID_PREFIX + opId;
        local.type = type;
        local.targetUuid = uuid;
        local.targetName = name;
        local.ipDigest = ipDigest;
        local.reason = parsed.reason;
        local.silent = silent;
        local.hidden = hidden;
        local.issuedAt = Instant.ofEpochMilli(now).toString();
        local.issuedByName = source.name();
        local.issuedByUuid = source.uuid() == null ? null : source.uuid().toString();
        if (parsed.durationSeconds != null) {
            local.durationSeconds = parsed.durationSeconds;
            local.expiresAt = Instant.ofEpochMilli(now)
                    .plusSeconds(parsed.durationSeconds.longValue()).toString();
        }
        names.remember(name);
        String mirrorKey = keyFor(local);
        // A warn to a player online here is shown now and uploaded as delivered, so no server
        // shows it again. Anything else is recorded and applied as before.
        boolean warnDelivered = "warn".equals(type) && showWarnNow(uuid, local, settings);
        if (warnDelivered) {
            // The player's older warn, if this server still held one, is closed with this one.
            if (mirror != null && mirrorKey != null) mirror.evict(mirrorKey);
        } else {
            if (mirror != null && !"kick".equals(type) && mirrorKey != null) {
                mirror.record(mirrorKey, local);
                // After the record, because the candidacy is recomputed from the mirror.
                refreshRevokeCandidacy(revokeFamily(type), uuid, name);
            }
            applyLive(uuid, local, settings);
        }
        Payload.Builder body = Payload.builder()
                .put("type", type)
                .put("targetUuid", uuid)
                .put("targetName", name)
                .put("reason", parsed.reason == null ? "" : parsed.reason)
                .put("silent", silent)
                .put("hidden", hidden)
                .put("source", "command")
                .put("opId", opId)
                .put("issuedAt", now);
        if (warnDelivered) {
            body.put("delivered", true);
        }
        if (parsed.durationSeconds != null) {
            putDuration(body, parsed.durationSeconds.longValue());
        }
        if (ipDigest != null) {
            body.put("ipDigest", ipDigest);
        }
        if (source.uuid() != null) {
            body.put("issuedByUuid", source.uuid().toString());
        }
        if (source.name() != null) {
            body.put("issuedByName", source.name());
        }
        enqueue("issue", opId, now, body.build());
        source.sendMessage(Msg.legacy("§a" + type + " issued for §f" + name));
        announce(PunishmentAnnouncement.issued(
                settings.announceIssue, viewOf(local, settings), now));
        flushSoon();
    }

    private void revoke(final CommandSource source, final String type, final String target,
            final String reason, final boolean silentFlag, final boolean publicFlag) {
        ModuleContext ctx = this.context;
        if ("unbanip".equals(type)) {
            unbanIp(ctx, source, target, reason, silentFlag, publicFlag);
            return;
        }
        PlayerHandle online = ctx.platform().players().byName(target).orElse(null);
        if (online != null) {
            submitRevoke(source, type, online.uuid().toString(), online.name(), reason,
                    silentFlag, publicFlag);
            return;
        }
        LastIpStore.PlayerIps seen = lastIps == null ? null : lastIps.byName(target);
        if (seen != null) {
            submitRevoke(source, type, seen.uuid, seen.name, reason, silentFlag, publicFlag);
            return;
        }
        source.sendMessage(Msg.legacy("§eResolving §f" + target + "§e..."));
        ctx.api().resolveName(target).whenComplete((resolved, failure) -> {
            if (failure != null || resolved == null) {
                ActivePunishment local = findByName(target, revokeTypes(type));
                if (local != null) {
                    submitRevoke(source, type, local.targetUuid, local.targetName, reason,
                            silentFlag, publicFlag);
                    return;
                }
                source.sendMessage(Msg.legacy("§cCould not resolve §f" + target));
                return;
            }
            submitRevoke(source, type, resolved.uuid(), resolved.username(), reason,
                    silentFlag, publicFlag);
        });
    }

    /**
     * {@code /unbanip <player|address>}: lifts the IP ban that covers an address, whoever it was
     * issued against.
     *
     * <p>{@code /unban} reaches an IP ban only through the account it was issued on. An alt caught
     * by that ban has no ban of its own, so {@code /unban <alt>} found nothing, and the moderator
     * had to know which account the ban was issued on. This takes the alt (or the address) and
     * lifts every IP ban on that address, plus any IP ban issued on the named account itself.
     *
     * <p>A player is resolved to the last address this server saw them on, which for an alt that
     * was refused is the banned address: a refused login is recorded before the ban check. So it
     * runs where {@link LastIpStore} lives, the proxy or a standalone server, as {@code /ipban}
     * does. An address typed in full is hashed with the guild's salt and never sent anywhere.
     *
     * <p>The lifts go through {@link #revokeMatches} one banned account at a time, so each one is
     * filed, evicted and announced exactly as {@code /unban <that account>} would have.
     */
    private void unbanIp(ModuleContext ctx, CommandSource source, String target, String reason,
            boolean silentFlag, boolean publicFlag) {
        if (ctx == null || mirror == null) {
            source.sendMessage(Msg.legacy("§cHeimdall punishments are not running on this server."));
            return;
        }
        PunishmentSettings settings = PunishmentSettings.from(ctx.config());
        if (settings.ipSalt.isEmpty()) {
            source.sendMessage(Msg.legacy("§cIP salt has not been pushed yet. Wait for config."));
            return;
        }
        // A name first, an address only when no player answers to it: Floodgate's default Bedrock
        // prefix is a dot, so ".BedrockAlt" is a player, not an address.
        String uuid = null;
        String ip = null;
        String label;
        boolean byAddress = false;
        PlayerHandle online = ctx.platform().players().byName(target).orElse(null);
        LastIpStore.PlayerIps seen = null;
        if (online != null) {
            uuid = online.uuid().toString();
            seen = lastIps == null ? null : lastIps.get(uuid);
        } else if (lastIps != null) {
            seen = lastIps.byName(target);
            if (seen != null) uuid = seen.uuid;
        }
        if (uuid == null) {
            String literal = addressLiteral(target);
            if (literal != null) {
                ip = literal;
                byAddress = true;
            }
        } else {
            ip = seen == null ? null : seen.lastIp;
        }
        if (byAddress) {
            label = "that address";
        } else {
            String shown = online != null ? online.name() : seen != null && seen.name != null ? seen.name : target;
            label = shown + "'s address";
            if (lastIps == null || ip == null || ip.isEmpty()) {
                // Only the proxy or a standalone server records addresses. Answering "no IP ban"
                // from anywhere else would be a claim about an address nobody looked up.
                source.sendMessage(Msg.legacy("§cNo last address for §f" + shown
                        + "§c. /unbanip <player> runs on the proxy or a standalone server, for a player "
                        + "who has connected there. It also takes the address itself."));
                return;
            }
        }
        String digest = PunishmentIp.hash(ip, settings.ipSalt);
        List<ActivePunishment> found = new ArrayList<ActivePunishment>();
        long now = System.currentTimeMillis();
        if (!digest.isEmpty()) {
            ActivePunishment onAddress = mirror.get("ipban:" + digest);
            if (onAddress != null && !onAddress.expired(now)) found.add(onAddress);
        }
        if (uuid != null) {
            List<ActivePunishment> own = activeOf(uuid, new String[] {"ipban"});
            for (int i = 0; i < own.size(); i++) {
                if (!found.contains(own.get(i))) found.add(own.get(i));
            }
        }
        found = liftableBy(source, found);
        if (found.isEmpty()) {
            // This server's copy is the whole active set, renewed on every poll, so it can answer
            // for an address. The bot cannot be asked by address in any case: it is never sent one.
            source.sendMessage(Msg.legacy("§eNo active IP ban on " + label + " in this server's ban list."));
            return;
        }
        // The reply and the announcement name the account the ban was issued on, as /unban's do.
        // That tells the moderator which account the alt shares an address with, which is what
        // lifting the ban means: hiding it in the reply while the announcement says it would not
        // keep it from anyone.
        // One revoke per banned account: the announcement and the completion index are both per
        // player, and an address can carry IP bans issued on two different accounts.
        Map<String, List<ActivePunishment>> byAccount = new java.util.LinkedHashMap<String, List<ActivePunishment>>();
        for (int i = 0; i < found.size(); i++) {
            ActivePunishment p = found.get(i);
            String account = p.targetUuid == null ? "" : p.targetUuid;
            List<ActivePunishment> group = byAccount.get(account);
            if (group == null) {
                group = new ArrayList<ActivePunishment>();
                byAccount.put(account, group);
            }
            group.add(p);
        }
        for (Map.Entry<String, List<ActivePunishment>> group : byAccount.entrySet()) {
            ActivePunishment first = group.getValue().get(0);
            String bannedUuid = group.getKey().isEmpty() ? null : group.getKey();
            // A ban held by address alone has no account name, and an announcement with no name
            // is dropped altogether, so it falls back to the address the moderator gave.
            String bannedName = first.targetName == null || first.targetName.isEmpty()
                    ? label : first.targetName;
            revokeMatches(ctx, source, "unban", bannedUuid, bannedName, reason, silentFlag,
                    publicFlag, group.getValue());
        }
    }

    /**
     * The address a moderator typed, in the form the login path records, or {@code null} when the
     * target is not an address.
     *
     * <p>Brackets and a port are dropped, and the rest is parsed as an IP literal and printed back
     * the way the platform prints a connecting player's address, so {@code 2001:db8::1} matches the
     * {@code 2001:db8:0:0:0:0:0:1} a proxy recorded and {@code ::ffff:1.2.3.4} matches
     * {@code 1.2.3.4}. Only characters an IP literal can hold reach the parser, so this never
     * becomes a DNS lookup.
     */
    static String addressLiteral(String target) {
        // A dotted part must be a real dotted quad before InetAddress sees it: one it cannot parse
        // as a literal (999.1.1.1) falls through to the resolver, a DNS lookup on whatever thread
        // ran the command.
        if (target == null) return null;
        String text = target.trim();
        if (text.startsWith("[")) {
            int close = text.indexOf(']');
            if (close < 0) return null;
            text = text.substring(1, close);
        } else if (text.indexOf(':') == text.lastIndexOf(':') && text.indexOf(':') > 0
                && text.indexOf('.') > 0) {
            // One colon after a dotted address is a port.
            if (!text.substring(text.indexOf(':') + 1).matches("\\d{1,5}")) return null;
            text = text.substring(0, text.indexOf(':'));
        }
        if (text.isEmpty() || (text.indexOf('.') < 0 && text.indexOf(':') < 0)) return null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex && c != '.' && c != ':') return null;
        }
        if (text.indexOf(':') < 0 && !isDottedQuad(text)) return null;
        if (text.indexOf(':') >= 0 && text.indexOf('.') >= 0
                && !isDottedQuad(text.substring(text.lastIndexOf(':') + 1))) return null;
        try {
            return java.net.InetAddress.getByName(text).getHostAddress();
        } catch (java.net.UnknownHostException | RuntimeException e) {
            return null;
        }
    }

    /** Four parts of 0 to 255, so InetAddress parses it as a literal and never resolves it. */
    private static boolean isDottedQuad(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) return false;
        for (int i = 0; i < parts.length; i++) {
            if (!parts[i].matches("\\d{1,3}") || Integer.parseInt(parts[i]) > 255) return false;
        }
        return true;
    }

    /**
     * Files the revoke and announces it.
     *
     * <p><strong>A revoke's silence defaults to the silence of the punishment it lifts, not to the
     * guild's setting.</strong> Announcing "Adam unbanned Steve" on a server that was never told
     * Steve was banned discloses the very thing the silent ban was hiding, and it discloses it
     * later, out of context, to everybody. The tunnel path has always read the flag off the row;
     * this is the same rule for a moderator typing the command.
     *
     * <p>{@code -s} and {@code -p} still override it, and still need
     * {@link SilenceDecision#OVERRIDE_PERMISSION} to do so - against this default rather than
     * against the guild's, so lifting a silent ban loudly is the privileged act it should be.
     *
     * <p>The first match decides when a verb lifts several rows at once ({@code /unban} takes a
     * ban and an ipban together). They are one player's punishments and the announcement is one
     * line, so there is one flag to read and the primary row is the one to read it from.
     *
     * <p>Package-private for the same reason as {@link #submitIssue}: the disabled-mid-request
     * case is only reachable from a test that calls it directly.
     */
    void submitRevoke(CommandSource source, String type, String uuid, String name,
            String reason, boolean silentFlag, boolean publicFlag) {
        ModuleContext ctx = this.context;
        // See submitIssue. Reached from inside the resolveName future, so the module can be gone
        // by the time this runs, and the settings read at the end of it would NPE inside a
        // CompletableFuture where nobody sees it.
        if (ctx == null) return;
        List<ActivePunishment> matches;
        if ("rollback".equals(type)) {
            ActivePunishment latest = latestActive(uuid);
            matches = latest == null
                    ? Collections.<ActivePunishment>emptyList()
                    : Collections.singletonList(latest);
        } else {
            matches = activeOf(uuid, revokeTypes(type));
        }
        matches = liftableBy(source, matches);
        if (!matches.isEmpty()) {
            revokeMatches(ctx, source, type, uuid, name, reason, silentFlag, publicFlag, matches);
            return;
        }
        revokeFromBot(ctx, source, type, uuid, name, reason, silentFlag, publicFlag);
    }

    /**
     * Asks the bot for what to lift when this server's mirror has nothing for the player.
     *
     * <p>The mirror is a copy, and a copy can be behind: a ban issued while this server was cut
     * off from the bot, say. "No active ban" from the copy alone sent nothing to the bot, so the
     * moderator was told the player was not banned while the bot went on enforcing it everywhere
     * else. The bot's answer is the record, so it decides, and when it cannot be asked the reply
     * says so rather than claiming there is nothing to lift.
     */
    private void revokeFromBot(final ModuleContext ctx, final CommandSource source, final String type,
            final String uuid, final String name, final String reason, final boolean silentFlag,
            final boolean publicFlag) {
        final String label = typeLabel(type);
        if (uuid == null || !ctx.api().isUsable()) {
            source.sendMessage(Msg.legacy("§eNo active " + label + " for §f" + name
                    + " §eon this server, and Heimdall is not connected to check. Nothing was revoked."));
            return;
        }
        final boolean seeHidden = maySeeHidden(source);
        ctx.api().playerPunishments(uuid, seeHidden).whenComplete((data, failure) -> {
            // Disabled while the lookup was in flight: the settings read further on would NPE.
            ModuleContext current = HeimdallPunishmentsModule.this.context;
            if (current == null) return;
            if (failure != null || data == null) {
                source.sendMessage(Msg.legacy("§eNo active " + label + " for §f" + name
                        + " §eon this server, and Heimdall could not be reached to check. Nothing was "
                        + "revoked; try again once it is back."));
                return;
            }
            List<ActivePunishment> found = withoutPendingRevokes(liftableBy(source,
                    activeRows(visibleRows(data.children("punishments"), seeHidden), uuid, type)));
            if (found.isEmpty()) {
                // The bot caps a player's history, newest first, so an old permanent ban can sit
                // past the end of what it sent.
                source.sendMessage(Msg.legacy(data.bool("truncated", false)
                        ? "§eNo active " + label + " for §f" + name + " §ein the newest part of their "
                                + "history the bot sent. Lift an older one from the dashboard."
                        : "§eNo active " + label + " for §f" + name));
                return;
            }
            revokeMatches(current, source, type, uuid, name, reason, silentFlag, publicFlag, found);
        });
    }

    /**
     * Drops rows this server has already queued a revoke for.
     *
     * <p>A second {@code /unban} before the first has reached the bot would otherwise find the row
     * still in force there, queue it again, and announce the lift twice.
     */
    private List<ActivePunishment> withoutPendingRevokes(List<ActivePunishment> rows) {
        PunishmentOutbox box = this.outbox;
        if (box == null || rows.isEmpty()) return rows;
        Set<String> pending = new java.util.HashSet<String>();
        List<PunishmentOutbox.Entry> queued = box.snapshot();
        for (int i = 0; i < queued.size(); i++) {
            if ("revoke".equals(queued.get(i).op)) pending.add(queued.get(i).payload.string("id", ""));
        }
        List<ActivePunishment> out = new ArrayList<ActivePunishment>();
        for (int i = 0; i < rows.size(); i++) {
            if (!pending.contains(rows.get(i).id)) out.add(rows.get(i));
        }
        return out;
    }

    /**
     * The bot's rows for one player that a revoke verb would lift: in force now, of the verb's
     * types, and for rollback only the newest. The same selection {@link #activeOf} and
     * {@link #latestActive} make from the mirror.
     */
    static List<ActivePunishment> activeRows(List<Payload> rows, String uuid, String type) {
        List<ActivePunishment> out = new ArrayList<ActivePunishment>();
        if (rows == null) return out;
        List<String> types = Arrays.asList(revokeTypes(type));
        long now = System.currentTimeMillis();
        for (int i = 0; i < rows.size(); i++) {
            Payload row = rows.get(i);
            // The bot derives this from the expiry, so a ban that ran out a minute ago says false.
            if (!row.bool("active", false)) continue;
            ActivePunishment p = fromPayload(row);
            if (p == null || !types.contains(p.type) || p.expired(now)) continue;
            if (p.id == null || p.id.isEmpty()) continue;
            if (p.targetUuid == null || p.targetUuid.isEmpty()) p.targetUuid = uuid;
            out.add(p);
        }
        if (!"rollback".equals(type) || out.size() <= 1) return out;
        ActivePunishment best = null;
        for (int i = 0; i < out.size(); i++) {
            if (best == null || out.get(i).issuedAtMillis() >= best.issuedAtMillis()) best = out.get(i);
        }
        return Collections.singletonList(best);
    }

    /**
     * Drops the rows this sender may not lift.
     *
     * <p>A hidden row is not liftable by somebody it does not exist for. Lifting it would announce
     * "Adam unbanned Steve" to a server that was never told about the ban, which is the
     * disclosure hiding it was for, and it would tell the moderator who typed the command that
     * a punishment they are not allowed to see is there.
     */
    private List<ActivePunishment> liftableBy(CommandSource source, List<ActivePunishment> matches) {
        if (maySeeHidden(source)) return matches;
        List<ActivePunishment> visible = new ArrayList<ActivePunishment>();
        for (int i = 0; i < matches.size(); i++) {
            if (matches.get(i).hidden) continue;
            visible.add(matches.get(i));
        }
        return visible;
    }

    /** Lifts rows already chosen, from the mirror or from the bot, and announces it. */
    private void revokeMatches(ModuleContext ctx, CommandSource source, String type, String uuid,
            String name, String reason, boolean silentFlag, boolean publicFlag,
            List<ActivePunishment> matches) {
        // A hidden row takes the silence decision out of play, in the same way issuing one does.
        // -p plus the silence override would otherwise publish "Adam unbanned Steve" to a server
        // that was never told about the ban: the disclosure hiding it was for, made later and out
        // of context. The flag is not refused, it simply cannot widen this.
        boolean liftedHidden = anyHidden(matches);
        boolean announceSilently;
        if (liftedHidden) {
            announceSilently = true;
        } else {
            SilenceDecision decision = SilenceDecision.decide(silentFlag, publicFlag,
                    matches.get(0).silent, mayOverrideSilence(source));
            if (decision.refused()) {
                source.sendMessage(Msg.legacy("§c" + SilenceDecision.REFUSAL_MESSAGE));
                return;
            }
            announceSilently = decision.silent();
        }
        long now = System.currentTimeMillis();
        for (int i = 0; i < matches.size(); i++) {
            ActivePunishment punishment = matches.get(i);
            String key = keyFor(punishment);
            if (mirror != null && key != null) {
                mirror.evict(key);
            }
            // The bot need not echo this revoke back here, so the next mute's screen and staff
            // alert start fresh now rather than when an echo arrives.
            if ("mute".equals(punishment.type)) {
                UUID muted = parseUuid(uuid);
                if (muted != null) {
                    muteScreenShown.remove(muted);
                    mutedChatAlerts.forget(muted);
                }
            }
            if ("freeze".equals(punishment.type)) {
                unfrozen(parseUuid(uuid));
            }
            String opId = UUID.randomUUID().toString();
            Payload.Builder body = Payload.builder()
                    .put("opId", opId)
                    .put("issuedAt", now)
                    .put("type", punishment.type)
                    .put("targetUuid", uuid)
                    .put("reason", reason == null ? "" : reason)
                    .put("revokedBy", source.name() == null ? "" : source.name());
            if (punishment.id != null && !punishment.id.startsWith("local-")) {
                body.put("id", punishment.id);
            }
            if (punishment.ipDigest != null) {
                body.put("ipDigest", punishment.ipDigest);
            }
            enqueue("revoke", opId, now, body.build());
        }
        // After every eviction rather than inside the loop: a family can hold two rows, and
        // recomputing while the second is still in the mirror would put the name straight back.
        for (int i = 0; i < matches.size(); i++) {
            refreshRevokeCandidacy(revokeFamily(matches.get(i).type), uuid, name);
        }
        source.sendMessage(Msg.legacy("§aRevoked " + matches.size() + " punishment(s) for §f" + name));
        // Once, on the verb the moderator typed, rather than once per matching row: /unban lifts a
        // ban and an ipban together, and "Adam unbanned Steve" twice is noise, not information.
        PunishmentSettings settings = PunishmentSettings.from(ctx.config());
        announce(PunishmentAnnouncement.revoked(settings.announceRevoke, type,
                revokeView(matches.get(0), name, source.name(), reason, announceSilently,
                        liftedHidden, settings),
                now));
        flushSoon();
    }

    /** Whether any row a revoke verb matched was hidden. One hidden row hides the whole line. */
    private static boolean anyHidden(List<ActivePunishment> matches) {
        for (int i = 0; i < matches.size(); i++) {
            if (matches.get(i).hidden) return true;
        }
        return false;
    }

    /**
     * Writes the length of an outgoing punishment, in both units.
     *
     * <p>Seconds are the real field: a 30 second mute is a thing moderators ask for, and the old
     * minute-granular key rounded it up to a minute.
     *
     * <p><strong>{@code durationMinutes} is kept for exactly one release, then deleted.</strong>
     * A bot deployed before the seconds field existed reads only the minutes key, and a payload
     * carrying neither reads to it as no length at all - which turns every temporary ban and mute
     * issued from a server that updated first into a permanent one. The two halves of a deploy
     * are never simultaneous, so the plugin sends both until the bot side is out everywhere.
     * Remove this method and both call sites in the release after that.
     *
     * <p>Rounded up rather than down, for the same reason: an older bot reading a floored
     * {@code 0} would apply no length at all, and a 30 second mute arriving there as a minute is
     * the behaviour that surface already had.
     */
    static void putDuration(Payload.Builder body, long seconds) {
        body.put("durationSeconds", seconds);
        body.put("durationMinutes", (seconds + 59L) / 60L);
    }

    private static String[] revokeTypes(String type) {
        String family = revokeFamily(type);
        // Anything else is rollback, which lifts whatever is newest of any kind.
        return family == null ? new String[] {"ban", "ipban", "mute", "warn"} : familyTypes(family);
    }

    private static String typeLabel(String type) {
        if ("unban".equals(type)) return "ban";
        if ("unmute".equals(type)) return "mute";
        if ("unwarn".equals(type)) return "warn";
        if ("unfreeze".equals(type)) return "freeze";
        if ("rollback".equals(type)) return "punishment";
        return type;
    }

    private Verdict onLogin(LoginAttempt attempt) {
        // Before the gate rather than after it: a player who is about to be denied is exactly the
        // one a moderator is about to type the name of, and a login is the first moment a proxy
        // learns a name at all.
        names.remember(attempt.username());
        if (lastIps != null && attempt.ipAddress() != null && !attempt.ipAddress().isEmpty()) {
            lastIps.record(attempt.uuid().toString(), attempt.username(), attempt.ipAddress(),
                    System.currentTimeMillis());
        }
        if (mirror == null) return Verdict.abstain();
        PunishmentSettings settings = PunishmentSettings.from(context.config());
        if (!settings.replaceMode()) return Verdict.abstain();
        ActivePunishment ban = mirror.get("ban:" + attempt.uuid().toString());
        if (ban != null && !ban.expired(System.currentTimeMillis())) {
            return Verdict.deny(render(ban, settings));
        }
        if (shouldCheckIpBan() && attempt.ipAddress() != null && !attempt.ipAddress().isEmpty()
                && !settings.ipSalt.isEmpty()) {
            String digest = PunishmentIp.hash(attempt.ipAddress(), settings.ipSalt);
            ActivePunishment ipban = mirror.get("ipban:" + digest);
            if (ipban != null && !ipban.expired(System.currentTimeMillis())) {
                return Verdict.deny(render(ipban, settings));
            }
        }
        ServerRole role = context.platform().role();
        if ((role == ServerRole.GATEKEEPER || role == ServerRole.STANDALONE)
                && attempt.ipAddress() != null && !attempt.ipAddress().isEmpty()) {
            Verdict geoDeny = geoDeny(attempt.ipAddress(), settings);
            if (geoDeny != null) return geoDeny;
            Verdict subnetDeny = subnetDeny(attempt.ipAddress(), settings);
            if (subnetDeny != null) return subnetDeny;
        }
        return Verdict.abstain();
    }

    private boolean shouldCheckIpBan() {
        ServerRole role = context.platform().role();
        if (role != ServerRole.ENFORCER) {
            return true;
        }
        return context.platform().forwardsPlayerIps();
    }

    private Verdict onChat(ChatMessage message) {
        if (mirror == null) return Verdict.abstain();
        // A freeze before the mode: it is enforced in hook mode too, where LiteBans owns
        // everything else, because LiteBans has no freeze of its own.
        ActivePunishment freeze = activeFreeze(message.senderUuid());
        if (freeze != null) return frozenChat(message, freeze);
        PunishmentSettings settings = PunishmentSettings.from(context.config());
        if (!settings.replaceMode()) return Verdict.abstain();
        ActivePunishment mute = mirror.get("mute:" + message.senderUuid());
        if (mute != null && !mute.expired(System.currentTimeMillis())) {
            // A chat-plugin channel line is dispatched only to decide whether to relay it, and
            // its verdict never reaches the player, so it must not use up the screen.
            // Nor does it alert staff: the line was not refused here, so there is nothing to tell.
            if (message.channel() != null) return Verdict.deny(renderReminder(mute, settings));
            // The notice first: staff are told the line was refused only once its refusal exists.
            Component notice = muteNotice(message.senderUuid(), mute, settings);
            alertStaff(message.senderUuid(), message.senderName(), mute, false, message.message());
            return Verdict.deny(notice);
        }
        return Verdict.abstain();
    }

    private Verdict onCommand(CommandAttempt attempt) {
        if (mirror == null) return Verdict.abstain();
        // Both lookups before the settings: settings are parsed per call, and most commands are
        // typed by players who are neither frozen nor muted. A freeze in either mode, for the
        // reason onChat gives.
        if (isFrozen(attempt.senderUuid())) {
            return Verdict.deny(FrozenPlayers.commandRefused());
        }
        ActivePunishment mute = mirror.get("mute:" + attempt.senderUuid());
        boolean muted = mute != null && !mute.expired(System.currentTimeMillis());
        if (!muted) return Verdict.abstain();
        PunishmentSettings settings = PunishmentSettings.from(context.config());
        if (!settings.replaceMode()) return Verdict.abstain();
        if (settings.blocksCommand(attempt.raw())) {
            Component notice = muteNotice(attempt.senderUuid(), mute, settings);
            alertStaff(attempt.senderUuid(), attempt.senderName(), mute, true, attempt.raw());
            return Verdict.deny(notice);
        }
        return Verdict.abstain();
    }

    /**
     * Tells opted-in staff on this server that a muted player tried to talk. Reached only where
     * the mute is enforced: chat and commands are intercepted on backends alone, so a proxy never
     * raises a second alert for the same line.
     */
    private void alertStaff(UUID sender, String senderName, ActivePunishment mute,
            boolean command, String said) {
        ModuleContext ctx = this.context;
        if (ctx == null || sender == null) return;
        mutedChatAlerts.raise(() -> {
            try {
                return ctx.platform().players().onlinePlayers();
            } catch (RuntimeException raced) {
                ctx.logger().debug(() -> "could not read the online list for a muted-chat alert: "
                        + raced);
                return null;
            }
        }, sender, senderName, mute.id, command, mute.hidden, said, System.currentTimeMillis());
    }

    /**
     * What a muted player is told when a message is refused: the full mute screen the first time
     * for this mute on this server, then the guild's reminder line. Keyed by the
     * mute's id, so a new mute shows its screen again.
     */
    private Component muteNotice(UUID player, ActivePunishment mute, PunishmentSettings settings) {
        return markMuteShown(player, mute) ? render(mute, settings) : renderReminder(mute, settings);
    }

    /**
     * Records that this mute's screen is being shown, answering whether it is news: false when
     * the screen was already shown for it. One atomic step, so a chat refusal and a live apply
     * racing each other show it once between them.
     */
    private boolean markMuteShown(UUID player, ActivePunishment mute) {
        String id = mute.id == null ? "" : mute.id;
        final boolean[] news = {false};
        muteScreenShown.compute(player, (key, ids) -> {
            if (ids != null && ids.contains(id)) return ids;
            news[0] = true;
            Set<String> next = new LinkedHashSet<String>();
            next.add(id);
            return next;
        });
        return news[0];
    }

    /** The same mute, now also known by the bot's id. Nothing when the player was not shown it. */
    private void muteAlsoKnownAs(UUID player, String knownId, String otherId) {
        if (player == null || knownId == null || otherId == null || otherId.isEmpty()) return;
        muteScreenShown.computeIfPresent(player, (key, ids) -> {
            if (!ids.contains(knownId)) return ids;
            Set<String> next = new LinkedHashSet<String>(ids);
            next.add(otherId);
            return next;
        });
    }

    /**
     * A frozen player's chat line: refused publicly, relayed to the staff on this server who hear
     * frozen players, and echoed back to the player so they can see it went somewhere.
     *
     * <p>A chat-plugin channel line is refused without relaying, for the reason the mute path
     * gives: it is dispatched only to decide whether to relay it, and the player's own line is
     * dispatched separately, so relaying both would put every line in front of staff twice.
     */
    private Verdict frozenChat(ChatMessage message, ActivePunishment freeze) {
        final Component line = FrozenPlayers.chatLine(
                message.senderName(), message.message(), freeze.hidden);
        if (message.channel() != null || line == null) {
            return Verdict.deny(FrozenPlayers.commandRefused());
        }
        final ModuleContext ctx = this.context;
        final UUID sender = message.senderUuid();
        final boolean hidden = freeze.hidden;
        if (ctx != null) {
            // On the server thread, because the audience is a permission check: see announce.
            ctx.platform().mainThread().execute(new Runnable() {
                @Override
                public void run() {
                    FrozenPlayers.tellStaff(onlineOrNull(ctx), line, hidden, sender);
                }
            });
        }
        // The player's own copy never says "(hidden)": that would tell them their freeze is being
        // kept from some of the staff.
        return Verdict.deny(hidden
                ? FrozenPlayers.chatLine(message.senderName(), message.message(), false)
                : line);
    }

    /** The online roster, or null when the platform would rather throw than guess. */
    private static Collection<PlayerHandle> onlineOrNull(ModuleContext ctx) {
        try {
            return ctx.platform().players().onlinePlayers();
        } catch (RuntimeException raced) {
            ctx.logger().debug(() -> "could not read the online list for a freeze notice: "
                    + raced);
            return null;
        }
    }

    /**
     * Shows a joining player their freeze, on the server they play on. A proxy says nothing: the
     * backend it hands them to does, and a player told twice is told by two servers that cannot
     * agree on when.
     */
    private void notifyFrozen(PlayerHandle player) {
        ModuleContext ctx = this.context;
        if (player == null || ctx == null) return;
        if (ctx.platform().role() == ServerRole.GATEKEEPER) return;
        ActivePunishment freeze = activeFreeze(player.uuid());
        if (freeze == null) return;
        player.sendMessage(render(freeze, PunishmentSettings.from(ctx.config())));
    }

    /** The repeat: every frozen player on this server, shown their freeze again. */
    private void remindFrozen() {
        final ModuleContext ctx = this.context;
        if (ctx == null || mirror == null) return;
        ctx.platform().mainThread().execute(new Runnable() {
            @Override
            public void run() {
                Collection<PlayerHandle> online = onlineOrNull(ctx);
                if (online == null) return;
                PunishmentSettings settings = null;
                for (PlayerHandle player : online) {
                    ActivePunishment freeze;
                    try {
                        freeze = activeFreeze(player.uuid());
                    } catch (RuntimeException gone) {
                        continue;
                    }
                    if (freeze == null) continue;
                    if (settings == null) settings = PunishmentSettings.from(ctx.config());
                    try {
                        player.sendMessage(render(freeze, settings));
                    } catch (RuntimeException gone) {
                        // Left between the snapshot and the send.
                    }
                }
            }
        });
    }

    /**
     * A freeze was lifted: the player is told on the server they play on, and a logout ban
     * waiting on them is dropped, since there is no longer a freeze to have escaped.
     */
    private void unfrozen(UUID uuid) {
        frozen.cancel(uuid);
        ModuleContext ctx = this.context;
        if (uuid == null || ctx == null) return;
        if (ctx.platform().role() == ServerRole.GATEKEEPER) return;
        PlayerHandle player = ctx.platform().players().byUuid(uuid).orElse(null);
        if (player == null) return;
        try {
            player.sendMessage(FrozenPlayers.released());
        } catch (RuntimeException gone) {
            // Left in the meantime.
        }
    }

    /**
     * A frozen player disconnected. Staff are told, and when the guild has turned the logout ban
     * on, a ban is held for {@link FrozenPlayers#LOGOUT_GRACE_MS} and fired if they have not come
     * back.
     *
     * <p><strong>Only where a disconnect is a disconnect:</strong> a proxy, or a server with no
     * proxy in front of it. A backend sees a quit every time a player changes server, so a backend
     * that acted on one would ban every frozen player who was moved, and alert staff each time.
     */
    private void frozenLoggedOut(PlayerHandle player) {
        final ModuleContext ctx = this.context;
        if (player == null || ctx == null) return;
        ServerRole role = ctx.platform().role();
        if (role != ServerRole.GATEKEEPER && role != ServerRole.STANDALONE) return;
        final ActivePunishment freeze = activeFreeze(player.uuid());
        if (freeze == null) return;
        // Banned while frozen: the ban removed them, staff already decided, and an alert that
        // they "logged out" would be wrong about both.
        if (bannedHere(player.uuid())) return;
        final UUID uuid = player.uuid();
        final String name = player.name();
        // Read now, while the kick is moments old, whatever happens next.
        final FrozenPlayers.KickRecord kick = frozen.lastKick(uuid, System.currentTimeMillis());
        final PunishmentSettings settings = PunishmentSettings.from(ctx.config());
        if (settings.hookMode() && LiteBansSupport.hooked()) {
            // A LiteBans ban reaches this server's records only after a round trip through the
            // bot, so at the moment it removes them it is not here yet. LiteBans itself knows,
            // and refuses to be asked on a server's main thread.
            // While it is asked, a rejoin or a Heimdall kick is recorded against this departure,
            // so neither is lost to the gap before anything is held.
            final FrozenPlayers.Departure departure = frozen.departing(uuid);
            try {
                ctx.executors().io().execute(new Runnable() {
                    @Override
                    public void run() {
                        // A failed lookup carries on: this only holds the ban, and the ban asks
                        // again, and stands down on a failure, before it fires.
                        boolean liteBansBan = Boolean.TRUE.equals(LiteBansSupport.banned(uuid));
                        if (!frozen.stands(uuid, departure)) return;
                        if (HeimdallPunishmentsModule.this.context != ctx || liteBansBan) {
                            frozen.conclude(uuid, departure, null, System.currentTimeMillis());
                            return;
                        }
                        frozenGone(ctx, uuid, name, freeze, kick, settings, departure);
                    }
                });
            } catch (RuntimeException stopping) {
                // The executor is shutting down with the module; nothing is held past that.
                frozen.conclude(uuid, departure, null, System.currentTimeMillis());
            }
            return;
        }
        frozenGone(ctx, uuid, name, freeze, kick, settings, null);
    }

    /**
     * The rest of {@link #frozenLoggedOut}, once it is known they were not banned. With a
     * {@code departure}, the lookup it waited on ran off the main thread, and anything held is
     * undone if they rejoined or were unfrozen while it was being set up.
     */
    private void frozenGone(final ModuleContext ctx, final UUID uuid, final String name,
            ActivePunishment freeze, FrozenPlayers.KickRecord kick, PunishmentSettings settings,
            FrozenPlayers.Departure departure) {
        // A Heimdall kick is staff's own decision, not the player escaping a check, so nothing is
        // held against them for it. Any other kick is reported as a kick but still holds the ban:
        // a player can provoke one (spam until the server kicks them), and staff can unfreeze to
        // stop it. The one exception is a server that went down under them, checked as the ban
        // fires.
        boolean kicked = kick.kind != FrozenPlayers.Kick.NONE;
        boolean ban = kick.kind != FrozenPlayers.Kick.HEIMDALL && settings.freezeLogoutBan
                && logoutBanPossible(settings, freeze);
        final boolean hidden = freeze.hidden;
        Registration held = null;
        if (ban) {
            final FrozenPlayers.KickRecord cause = kick;
            final Registration[] timer = new Registration[1];
            timer[0] = ctx.scheduleOnce(new Runnable() {
                @Override
                public void run() {
                    Registration self = timer[0];
                    boolean waiting = frozen.release(uuid, self);
                    // Closed once it has run, so a fired timer is not kept until the module stops.
                    if (self != null) self.close();
                    if (!waiting) return;
                    fireLogoutBan(ctx, uuid, name, hidden, cause);
                }
            }, FrozenPlayers.LOGOUT_GRACE_MS);
            held = timer[0];
        }
        long now = System.currentTimeMillis();
        if (departure != null) {
            FrozenPlayers.Outcome outcome = frozen.conclude(uuid, departure, held, now);
            if (outcome != FrozenPlayers.Outcome.STOOD && held != null) held.close();
            // Back, unfrozen or gone again while LiteBans was asked: staff are told nothing.
            if (outcome == FrozenPlayers.Outcome.GONE) return;
            if (outcome == FrozenPlayers.Outcome.KICKED) {
                kicked = true;
                ban = false;
            }
        } else if (held != null) {
            frozen.hold(uuid, held, now);
        }
        final Component alert = kicked
                ? FrozenPlayers.kickedAlert(name, hidden, ban)
                : FrozenPlayers.logoutAlert(name, hidden, ban);
        ctx.platform().mainThread().execute(new Runnable() {
            @Override
            public void run() {
                FrozenPlayers.tellStaff(onlineOrNull(ctx), alert, hidden, uuid);
            }
        });
        ctx.logger().info(name + (kicked ? " was kicked" : " logged out") + " while frozen"
                + (ban ? "; banning in " + (FrozenPlayers.LOGOUT_GRACE_MS / 1000L)
                        + "s unless they return" : ""));
    }

    /**
     * A held logout ban whose grace has run out. When a kick from another server put them out,
     * that server is checked first: one that did not answer a ping shortly after the kick, or
     * does not answer one now, crashed or was shutting down, and a player it dropped had nowhere
     * to come back to.
     */
    private void fireLogoutBan(final ModuleContext ctx, final UUID uuid, final String name,
            final boolean hidden, FrozenPlayers.KickRecord kick) {
        if (kick == null || kick.server == null) {
            banOffThread(ctx, uuid, name);
            return;
        }
        if (kick.serverDown) {
            serverWasDown(ctx, uuid, name, hidden);
            return;
        }
        ping(ctx, kick.server, new java.util.function.Consumer<Boolean>() {
            @Override
            public void accept(Boolean up) {
                if (up.booleanValue()) {
                    banOffThread(ctx, uuid, name);
                } else {
                    serverWasDown(ctx, uuid, name, hidden);
                }
            }
        });
    }

    private void serverWasDown(final ModuleContext ctx, final UUID uuid, String name,
            final boolean hidden) {
        if (this.context != ctx) return;
        ctx.logger().info("Not banning " + name + " for leaving while frozen: the server that"
                + " kicked them did not answer");
        final Component alert = FrozenPlayers.serverDownAlert(name, hidden);
        ctx.platform().mainThread().execute(new Runnable() {
            @Override
            public void run() {
                FrozenPlayers.tellStaff(onlineOrNull(ctx), alert, hidden, uuid);
            }
        });
    }

    /**
     * Pings a server and answers exactly once: {@code true} when it replied. No answer within
     * {@link FrozenPlayers#PING_TIMEOUT_MS} counts as not answering, so a platform whose ping
     * never calls back cannot leave the question open. A probe that cannot even start says
     * nothing about the server, and answers {@code true}, so the ban the guild asked for goes
     * ahead.
     */
    private static void ping(ModuleContext ctx, ServerProbe server,
            final java.util.function.Consumer<Boolean> answer) {
        final java.util.concurrent.atomic.AtomicBoolean answered =
                new java.util.concurrent.atomic.AtomicBoolean();
        final Registration[] deadline = new Registration[1];
        final java.util.function.Consumer<Boolean> once = new java.util.function.Consumer<Boolean>() {
            @Override
            public void accept(Boolean up) {
                if (!answered.compareAndSet(false, true)) return;
                Registration timer = deadline[0];
                if (timer != null) timer.close();
                answer.accept(Boolean.TRUE.equals(up));
            }
        };
        deadline[0] = ctx.scheduleOnce(new Runnable() {
            @Override
            public void run() {
                once.accept(Boolean.FALSE);
            }
        }, FrozenPlayers.PING_TIMEOUT_MS);
        try {
            server.reachable(once);
        } catch (RuntimeException failed) {
            once.accept(Boolean.TRUE);
        }
    }

    /** {@link #fireLogoutBan} as the grace timer runs it. Tests only. */
    void fireLogoutBanForTest(UUID uuid, String name, boolean hidden,
            FrozenPlayers.KickRecord kick) {
        ModuleContext ctx = this.context;
        if (ctx != null) fireLogoutBan(ctx, uuid, name, hidden, kick);
    }

    /** Runs {@link #banFrozenLogout} where a LiteBans lookup is allowed. */
    private void banOffThread(final ModuleContext ctx, final UUID uuid, final String name) {
        try {
            ctx.executors().io().execute(new Runnable() {
                @Override
                public void run() {
                    banFrozenLogout(uuid, name);
                }
            });
        } catch (RuntimeException stopping) {
            // The module is stopping, which cancels every held ban anyway.
        }
    }

    /**
     * Whether a ban or an IP ban this server knows of is in force on the player. IP bans are
     * filed under the address, so they are found by the player they name.
     */
    private boolean bannedHere(UUID uuid) {
        if (uuid == null) return false;
        return activeFor("ban", uuid) != null
                || !activeOf(uuid.toString(), new String[] {"ipban"}).isEmpty();
    }

    /**
     * Whether this server can carry out a logout ban in the current mode: replace mode always, as
     * Heimdall is the ban system; hook mode only where LiteBans is installed, because LiteBans is
     * the one keeping banned players out and a Heimdall row it never heard of would keep out
     * nobody. Offenses-only has no native bans at all.
     *
     * <p>Not for a hidden freeze in hook mode: LiteBans has no hidden bans, so the ban would reach
     * every staff lookup and the public bans page, naming the freeze it came from.
     */
    private static boolean logoutBanPossible(PunishmentSettings settings, ActivePunishment freeze) {
        if (settings.replaceMode()) return true;
        return settings.hookMode() && LiteBansSupport.hooked() && !freeze.hidden;
    }

    /**
     * Fires a held logout ban, after checking that it still makes sense: the player is still
     * frozen, still gone, and not already banned (a moderator who banned them in the meantime
     * has already decided).
     */
    void banFrozenLogout(UUID uuid, String name) {
        ModuleContext ctx = this.context;
        if (ctx == null || uuid == null) return;
        ActivePunishment freeze = activeFreeze(uuid);
        if (freeze == null) return;
        if (ctx.platform().players().byUuid(uuid).isPresent()) return;
        if (bannedHere(uuid)) return;
        PunishmentSettings settings = PunishmentSettings.from(ctx.config());
        if (!settings.freezeLogoutBan) return;
        long seconds = settings.freezeLogoutBanSeconds;
        if (settings.replaceMode()) {
            List<String> args = new ArrayList<String>();
            args.add(name);
            args.add(seconds > 0L ? seconds + "s" : "perm");
            args.addAll(Arrays.asList(FrozenPlayers.LOGOUT_BAN_REASON.split(" ")));
            PunishmentParser.Parsed parsed = PunishmentParser.parse(args);
            // Always silent, whatever the guild announces: the reason names the freeze, and a
            // freeze is only ever told to staff. Hidden when the freeze was, so a ban for leaving
            // a hidden freeze does not show the freeze to staff it was hidden from either.
            boolean hidden = freeze.hidden;
            submitIssue(LOGOUT_BAN_ISSUER, "ban", uuid.toString(), name, parsed, true, hidden);
            ctx.logger().info("Banned " + name + " for logging out while frozen");
            return;
        }
        if (settings.hookMode() && !freeze.hidden) {
            // Banned in LiteBans in the meantime: that ban has not reached this server's records
            // yet, and the console holds LiteBans' override, so a second ban would replace it.
            // A lookup that failed cannot rule that out, so it stands down too, and says so.
            Boolean liteBansBan = LiteBansSupport.banned(uuid);
            if (Boolean.TRUE.equals(liteBansBan)) return;
            if (liteBansBan == null) {
                ctx.logger().warn("Not banning " + name + " for leaving while frozen: LiteBans"
                        + " could not be asked whether it already bans them");
                final Component alert = FrozenPlayers.liteBansUnknownAlert(name, false);
                final ModuleContext here = ctx;
                final UUID target = uuid;
                ctx.platform().mainThread().execute(new Runnable() {
                    @Override
                    public void run() {
                        FrozenPlayers.tellStaff(onlineOrNull(here), alert, false, target);
                    }
                });
                return;
            }
            // Silent for the same reason as above.
            LiteBansSupport.banFrozenLogout(ctx, uuid, seconds, true);
        }
    }

    /**
     * Who a logout ban is issued by: nobody typed it, so it is filed under the plugin. What the
     * issue path says back to its sender has nobody to go to, and {@link #banFrozenLogout} logs
     * the ban itself.
     */
    private static final CommandSource LOGOUT_BAN_ISSUER = new CommandSource() {
        @Override
        public String name() {
            return "Heimdall";
        }

        @Override
        public UUID uuid() {
            return null;
        }

        @Override
        public boolean isPlayer() {
            return false;
        }

        @Override
        public boolean hasPermission(String node) {
            return true;
        }

        @Override
        public void sendMessage(Component message) {
        }
    };

    static Component renderReminder(ActivePunishment mute, PunishmentSettings settings) {
        return Template.render(settings.muteReminderScreen,
                viewOf(mute, settings).tokens(System.currentTimeMillis()));
    }

    private void notifyWarn(PlayerHandle player) {
        if (player == null || mirror == null || context == null) return;
        PunishmentSettings settings = PunishmentSettings.from(context.config());
        if (!settings.replaceMode() || !showsWarns()) return;
        ActivePunishment warn = mirror.get("warn:" + player.uuid());
        if (warn == null || warn.expired(System.currentTimeMillis())) return;
        player.sendMessage(render(warn, settings));
        warnShown(warn);
    }

    /**
     * Whether this server is the one that shows a player their warns: the proxy, or a server with
     * no proxy in front of it, or a backend whose proxy does not run Heimdall.
     *
     * <p>A warn is news, shown once. On a network every server holds the same warn in its mirror,
     * and each one used to show it at every join, so a player saw it once from the proxy and again
     * from every backend they switched to, at every login, forever. The proxy sees every player on
     * the network, so it is the one place that can show it once.
     *
     * <p>A backend cannot tell from its own config whether its proxy runs Heimdall: proxy
     * forwarding is on either way, so it resolves {@code ENFORCER} in both cases. The bot sees
     * every connection and says ({@code proxyShowsWarns} on a warn frame and on the sync), and a
     * backend with no such proxy shows warns itself.
     */
    private boolean showsWarns() {
        ModuleContext ctx = this.context;
        if (ctx == null) return false;
        ServerRole role = ctx.platform().role();
        if (role == ServerRole.ENFORCER) return !proxyShowsWarns;
        return role == ServerRole.GATEKEEPER || role == ServerRole.STANDALONE;
    }

    /**
     * Records that a warn reached its player: drops it from the mirror, so the next join does not
     * show it again, and tells the bot, which marks it (and the player's older warns) delivered,
     * leaves it out of every server's sync, and tells the other servers to drop their copy.
     *
     * <p>A warn still queued for upload has only a local id, so the bot has nothing to acknowledge
     * yet: the queued issue carries {@code delivered} instead. The acknowledgement goes through the
     * outbox, so a bot that is unreachable now still hears about it. A bot older than the route
     * answers 404 and the entry is dropped, which leaves that bot's behaviour as it was.
     */
    private void warnShown(ActivePunishment warn) {
        if (warn == null || warn.targetUuid == null) return;
        MirrorStore<ActivePunishment> store = this.mirror;
        if (store != null) {
            String key = "warn:" + warn.targetUuid;
            ActivePunishment held = store.get(key);
            if (held == null || sameId(held.id, warn.id)) store.evict(key);
        }
        String id = warn.id == null ? "" : warn.id;
        if (id.isEmpty()) return;
        PunishmentOutbox box = this.outbox;
        if (id.startsWith(LOCAL_ID_PREFIX)) {
            if (box != null) box.markIssueDelivered(id.substring(LOCAL_ID_PREFIX.length()));
            return;
        }
        long now = System.currentTimeMillis();
        enqueue(OP_DELIVERED, OP_DELIVERED + "-" + id, now, Payload.builder().put("id", id).build());
        flushSoon();
    }

    private static boolean sameId(String left, String right) {
        return left != null && left.equals(right);
    }

    /**
     * {@code punish.delivered}: another server showed the player a warn. Drops this server's copy
     * when it is one of the warns the bot marked, so this server does not show it again.
     */
    private TunnelMessageHandler deliveredHandler() {
        return new TunnelMessageHandler() {
            @Override
            public void onMessage(Envelope envelope) {
                MirrorStore<ActivePunishment> store = mirror;
                if (store == null) return;
                Payload payload = envelope.payload();
                String uuid = payload.string("targetUuid", "");
                if (uuid.isEmpty()) return;
                String key = "warn:" + uuid;
                ActivePunishment held = store.get(key);
                if (held != null && payload.strings("ids").contains(held.id)) {
                    store.evict(key);
                }
            }
        };
    }

    private TunnelMessageHandler applyHandler() {
        return new TunnelMessageHandler() {
            @Override
            public void onMessage(Envelope envelope) {
                Payload payload = envelope.payload();
                ActivePunishment p = fromPayload(payload);
                if (p == null || mirror == null) return;
                boolean echo = isOwnEcho(payload.string("opId", ""));
                PunishmentSettings settings = PunishmentSettings.from(context.config());
                boolean announced = echo
                        || liteBansAnnounced(payload.string("source", ""), settings);
                if ("kick".equals(p.type)) {
                    waiveForHeimdallKick(p);
                    applyLive(p.targetUuid, p, settings);
                    if (!announced) announce(announcementFor(p, settings));
                    return;
                }
                String key = keyFor(p);
                if (key == null) return;
                names.remember(p.targetName);
                if ("warn".equals(p.type) && payload.has("proxyShowsWarns")) {
                    proxyShowsWarns = payload.bool("proxyShowsWarns", false);
                }
                if ("warn".equals(p.type) && !payload.string("deliveredAt", "").isEmpty()) {
                    if ("hook".equalsIgnoreCase(payload.string("source", ""))) {
                        // LiteBans showed its own warn. That says nothing about a Heimdall warn
                        // this server still holds for the player, which stays to be shown.
                        ActivePunishment held = mirror.get(key);
                        if (held != null && sameId(held.id, p.id)) mirror.evict(key);
                    } else {
                        // Shown by another server, which also closed the player's older warns:
                        // this server has nothing left to show.
                        mirror.evict(key);
                    }
                    if (!announced) announce(announcementFor(p, settings));
                    return;
                }
                mirror.record(key, p);
                refreshRevokeCandidacy(revokeFamily(p.type), p.targetUuid, p.targetName);
                if (echo && "mute".equals(p.type)) {
                    // This server issued it and already told the player, under the stand-in id.
                    // The echo can beat the upload's response, which then finds no stand-in to
                    // rename, so the shown id moves to the bot's here as well.
                    muteAlsoKnownAs(parseUuid(p.targetUuid),
                            LOCAL_ID_PREFIX + payload.string("opId", ""), p.id);
                } else {
                    applyLive(p.targetUuid, p, settings);
                }
                if (!announced) announce(announcementFor(p, settings));
            }
        };
    }

    /**
     * Whether LiteBans has already announced the punishment a frame describes, so a Heimdall line
     * would be the same news twice.
     *
     * <p>{@code source} is the punishment's own source on a {@code punish.apply} frame, and the
     * revoke's {@code revokeSource} on a {@code punish.revoke} frame. {@code hook} means the
     * LiteBans event bridge reported it: LiteBans ran it and broadcast its own line before the
     * bot ever heard of it. The bridge posts from the server that ran the command, the bot fans
     * the frame out to the others, and the proxy in front announced it again, so one mute on a
     * backend produced two chat lines (reported 2026-10-16). Any other source is something
     * LiteBans never saw (the dashboard, Discord, {@code /offend}, a native command elsewhere),
     * so Heimdall's line is the only one there is.
     *
     * <p>An absent source is an older bot, which never sent one, and then nothing on the frame
     * tells a LiteBans punishment from a dashboard one. It falls back to the mode. In replace
     * mode Heimdall is the punishment system and announces. In hook and offenses-only mode
     * nearly every frame is a LiteBans punishment already announced, so it stays quiet. The cost
     * is that a dashboard punishment sent by an older bot in those two modes goes unannounced.
     */
    static boolean liteBansAnnounced(String source, PunishmentSettings settings) {
        String s = source == null ? "" : source.trim();
        if (s.isEmpty()) return !settings.replaceMode();
        return "hook".equalsIgnoreCase(s);
    }

    /**
     * Whether a {@code punish.revoke} frame describes something a server should be told about.
     *
     * <p>A revoke frame carries {@code revokeCause}, and only {@code manual} is a moderator
     * deciding to lift a punishment. The other two are bookkeeping, and announcing them would be
     * worse than noise:
     *
     * <ul>
     *   <li>{@code expiry} - a temporary ban reached its end. Every tempban would produce a second
     *       chat line hours or days later, attributed to nobody, telling a server something it can
     *       already see. Nothing decided anything.
     *   <li>{@code override} - the punishment was replaced by a newer one for the same player. The
     *       apply frame for the replacement is the event, and it announces itself; a paired
     *       "unbanned" beside it reads as the moderator having undone their own ban.
     * </ul>
     *
     * <p>An absent cause is treated as {@code manual}. That is the only safe reading: it is what
     * an older bot sends, and every revoke an older bot sends is a lifting, since expiry and
     * override are what the field was added to distinguish. Unknown causes are announced too, for
     * the same reason - a new cause the plugin has never heard of is more likely to be a lifting
     * with a name than a sweep, and a plugin that stayed quiet for anything it did not recognise
     * would silently stop announcing the day the bot renamed the value.
     *
     * <p>The bot sends an empty {@code revokedBy} for non-manual causes, so an announcement that
     * slipped through would be attributed to "Console", which is a second reason not to make one.
     */
    static boolean announceableRevoke(String revokeCause) {
        if (revokeCause == null) return true;
        String cause = revokeCause.trim().toLowerCase(Locale.ROOT);
        return !"expiry".equals(cause) && !"override".equals(cause);
    }

    /** Records an operation id as ours, dropping the oldest once {@link #ECHO_MEMORY} is full. */
    private void rememberIssued(String opId) {
        if (opId == null || opId.isEmpty()) return;
        synchronized (locallyIssued) {
            locallyIssued.remove(opId);
            locallyIssued.add(opId);
            while (locallyIssued.size() > ECHO_MEMORY) {
                Iterator<String> oldest = locallyIssued.iterator();
                oldest.next();
                oldest.remove();
            }
        }
    }

    /**
     * Whether an incoming apply frame is this server's own punishment coming back.
     *
     * <p>Consumed rather than merely read: an operation id is used once, and forgetting it here
     * keeps the memory to punishments whose echo has not arrived yet. A frame with no
     * {@code opId} is somebody else's by definition, since every id we put in this set we minted.
     */
    boolean isOwnEcho(String opId) {
        if (opId == null || opId.isEmpty()) return false;
        return locallyIssued.remove(opId);
    }

    /**
     * The line for a punishment that arrived over the tunnel, rather than one typed here.
     *
     * <p>Everything it needs is on the row, which is why a punishment issued from Discord or the
     * dashboard reads the same in chat as one typed in-game: the same issuer name, the same
     * duration, the same {@code silent} flag the bot stored. The remaining duration is computed
     * from {@code expiresAt} because the wire carries an instant rather than a length, and a ban
     * set for a week two days ago has five days left, which is the true answer to the question
     * the line is asking.
     */
    private static PunishmentAnnouncement announcementFor(ActivePunishment p,
            PunishmentSettings settings) {
        // The audience is read off the row by viewOf, which forces silent whenever hidden is set.
        return PunishmentAnnouncement.issued(
                settings.announceIssue, viewOf(p, settings), System.currentTimeMillis());
    }

    private TunnelMessageHandler importHandler() {
        return new TunnelMessageHandler() {
            @Override
            public void onMessage(Envelope envelope) {
                ModuleContext ctx = HeimdallPunishmentsModule.this.context;
                if (ctx == null) return;
                // A preview is only ever asked of a client that declared punishpreview@1, which is
                // this one: the bot asking is the proof it reads the flag.
                boolean dryRun = envelope.payload().bool("dryRun", false);
                // Hands off at once: this is the tunnel's thread, and the import reads whole tables.
                if (!startImport(ctx, consoleProgress(ctx), dryRun)) {
                    ctx.logger().warn("punishment import requested while one is already running; ignored");
                }
            }
        };
    }

    private boolean startImport(ModuleContext ctx, PunishmentImporters.Progress progress,
            boolean dryRun) {
        return PunishmentImporters.start(ctx, lastIps, progress, dryRun);
    }

    /** {@code --dry-run}, or {@code --preview}, anywhere in the arguments of {@code /hd import}. */
    static boolean isDryRun(List<String> args) {
        if (args == null) return false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i) == null ? "" : args.get(i).trim().toLowerCase(Locale.ROOT);
            if ("--dry-run".equals(arg) || "--dryrun".equals(arg) || "--preview".equals(arg)) {
                return true;
            }
        }
        return false;
    }

    private static PunishmentImporters.Progress consoleProgress(final ModuleContext ctx) {
        return new PunishmentImporters.Progress() {
            @Override
            public void line(String message) {
                ctx.logger().info(message);
            }
        };
    }

    /**
     * {@code /hd import}: the dashboard's Run import, from the game or the console.
     *
     * <p>Allowed in every mode. Importing is how a server moves off LiteBans, so it has to work
     * while LiteBans is still the one enforcing. Lines go to whoever ran it and to the console.
     *
     * <p>{@code --dry-run} is the dashboard's Preview import. It is refused, rather than run, when
     * the bot has not accepted {@code punishpreview@1}: an older bot ignores the flag, and the
     * preview would import everything it was meant only to count.
     */
    private void runImportCommand(final CommandSource source, ModuleContext ctx, List<String> args) {
        final boolean dryRun = isDryRun(args);
        if (dryRun && !ctx.tunnel().peerAccepts(Capabilities.PUNISH_PREVIEW)) {
            source.sendMessage(Msg.legacy("§cThis bot cannot preview an import yet, or is not "
                    + "connected. Nothing was run."));
            return;
        }
        final ModuleContext context = ctx;
        PunishmentImporters.Progress progress = new PunishmentImporters.Progress() {
            @Override
            public void line(String message) {
                context.logger().info(message);
                source.sendMessage(Msg.legacy("§7[import] §f" + message));
            }
        };
        if (!startImport(ctx, progress, dryRun)) {
            source.sendMessage(Msg.legacy("§eAn import is already running on this server."));
            return;
        }
        source.sendMessage(Msg.legacy(dryRun
                ? "§aPreview started. Nothing is written. Progress follows here and in the console."
                : "§aImport started. Progress follows here and in the console."));
    }

    /**
     * Answers the dashboard's alt list: {@code dupeip.query {uuid}} in, {@code dupeip_result
     * {uuid, alts}} back on the same envelope id.
     *
     * <p>The same question {@code /dupeip} answers in chat, over the tunnel, and deliberately from
     * the same {@link LastIpStore#altsOf} so the two cannot drift into disagreeing about who an alt
     * is.
     *
     * <h2>The wire shape</h2>
     *
     * <pre>{@code
     * {
     *   "uuid": "<the uuid asked about, echoed>",
     *   "supported": true,
     *   "known": true,
     *   "alts": [ { "uuid": "...", "name": "Alex", "lastSeenAt": 1757000000000 } ],
     *   "truncated": false
     * }
     * }</pre>
     *
     * <p>{@code name} is the last name <strong>this server</strong> saw, and nothing refreshes it:
     * a player who has since changed their Mojang name is listed under the old one until they next
     * log in. It is a label for whoever is reading. {@code uuid} is the identity, and is what the
     * bot should join on. The key is omitted entirely rather than sent empty when the store has
     * never seen a name, so "no name recorded" is distinguishable from a player called "".
     *
     * <p>{@code lastSeenAt} is epoch milliseconds, taken from the last login this server recorded.
     *
     * <p>{@code truncated} says the answer was cut at {@link #DUPEIP_ALT_LIMIT}, so the bot can say
     * "50+" rather than imply it has the whole list. Rows come newest first, which is the order
     * that makes a cut list the useful half rather than an arbitrary one.
     *
     * <h2>supported and known, and why neither is just an empty list</h2>
     *
     * <p>An empty {@code alts} has three causes that mean entirely different things, and a reply
     * that could not separate them would be read as the mildest one:
     *
     * <ul>
     *   <li>{@code supported: false} - this server holds no last-address data at all. Only a
     *       gatekeeper or a standalone server opens a {@link LastIpStore}; an enforcer never does,
     *       and neither does a server part-way through disabling the module.
     *   <li>{@code known: false} - the server has the data and looked, but has no address on file
     *       for this player: it has never seen them, or the uuid was empty or malformed. Always
     *       false when {@code supported} is, since a server with no store knows nothing.
     *   <li>both true, {@code alts} empty - the real answer. This player has been here, and nobody
     *       else has connected from the address they last used.
     * </ul>
     *
     * <p>Only the third is a finding. A dashboard that showed "no shared addresses" for the first
     * two would be offering a reassurance the server never gave, about a player nobody has ever
     * checked.
     *
     * <p>It replies in all three cases. The bot holds a correlated future regardless, and a silent
     * backend costs it the full request timeout to learn what a flag says at once. Same rule as
     * {@code RemoteRequestWiring}'s: every path ends in a reply.
     *
     * <p>Package-private so a test can hold a handler across a disable and prove the two captured
     * references below are what make that safe.
     *
     * @param tunnel captured at subscribe time rather than read from the volatile context field, so
     *     a disable racing an in-flight request cannot turn the reply into a
     *     {@code NullPointerException} and a dangling bot future
     * @param logger captured for the same reason
     */
    TunnelMessageHandler dupeipHandler(final TunnelBus tunnel, final HeimdallLogger logger) {
        return new TunnelMessageHandler() {
            @Override
            public void onMessage(final Envelope envelope) {
                String uuid = envelope.payload().string("uuid", "").trim();
                LastIpStore ips = lastIps;
                LastIpStore.Alts found = ips == null || uuid.isEmpty()
                        ? null
                        : ips.altsOf(uuid, DUPEIP_ALT_LIMIT);
                List<Payload> alts = new ArrayList<Payload>();
                if (found != null) {
                    for (int i = 0; i < found.rows.size(); i++) {
                        LastIpStore.Alt alt = found.rows.get(i);
                        Payload.Builder row = Payload.builder()
                                .put("uuid", alt.uuid == null ? "" : alt.uuid);
                        if (alt.name != null) {
                            row.put("name", alt.name);
                        }
                        alts.add(row.put("lastSeenAt", alt.seenAt).build());
                    }
                }
                Payload answer = Payload.builder()
                        .put("uuid", uuid)
                        .put("supported", ips != null)
                        .put("known", found != null && found.addressKnown)
                        .putChildren("alts", alts)
                        .put("truncated", found != null && found.truncated)
                        .build();
                try {
                    tunnel.reply(envelope.id(), DUPEIP_RESULT, answer);
                } catch (RuntimeException failed) {
                    // The tunnel can drop between a frame arriving and its answer going out.
                    // Nothing can be done about that, and the bot times out, which is the honest
                    // outcome of a dead link. It must not escape the handler as an exception.
                    logger.debug(() -> "could not reply '" + DUPEIP_RESULT + "' to request "
                            + envelope.id() + ": " + failed);
                }
            }
        };
    }

    private TunnelMessageHandler revokeHandler() {
        return new TunnelMessageHandler() {
            @Override
            public void onMessage(Envelope envelope) {
                if (mirror == null) return;
                Payload payload = envelope.payload();
                // Before the mirror, and whether or not this server's mirror holds the row: in
                // hook mode LiteBans is what keeps the player out, so the revoke is not done
                // until LiteBans has lifted it as well.
                LiteBansSupport.liftRevoked(context, payload);
                String type = payload.string("type", "");
                String uuid = payload.string("targetUuid", "");
                String digest = payload.string("ipDigest", "");
                String key = null;
                if ("ipban".equals(type) && !digest.isEmpty()) {
                    key = "ipban:" + digest;
                } else if (!uuid.isEmpty() && !type.isEmpty()) {
                    key = type + ":" + uuid;
                }
                if (key == null) return;
                // Read before the evict: the row is the only thing that knows the player's name
                // and whether the punishment was silent, and the revoke frame carries neither.
                // Announcing an unban more loudly than the ban it lifts would undo the silence
                // the moderator asked for.
                ActivePunishment lifted = mirror.get(key);
                mirror.evict(key);
                if ("mute".equals(type)) {
                    UUID player = parseUuid(uuid);
                    if (player != null) {
                        muteScreenShown.remove(player);
                        mutedChatAlerts.forget(player);
                    }
                }
                // Only when this server held it: a revoke frame for a freeze this server never
                // had says nothing to a player it never stopped. And not for an override, which
                // is a new freeze replacing this one: the player is still frozen, and a logout
                // ban waiting on them still stands.
                if ("freeze".equals(type) && lifted != null
                        && !"override".equalsIgnoreCase(payload.string("revokeCause", "").trim())) {
                    unfrozen(parseUuid(uuid));
                }
                if (lifted == null) return;
                refreshRevokeCandidacy(
                        revokeFamily(lifted.type), lifted.targetUuid, lifted.targetName);
                if (!announceableRevoke(payload.string("revokeCause", ""))) return;
                PunishmentSettings settings = PunishmentSettings.from(context.config());
                // revokeSource is who lifted it. Not "source", which a newer bot also sends on
                // this frame and which names where the ROW came from: a dashboard lift of a
                // LiteBans row is Heimdall's to announce, because LiteBans never broadcast it.
                if (liteBansAnnounced(payload.string("revokeSource", ""), settings)) return;
                // Hidden is read off the row being lifted, never off a flag, so a revoke frame
                // about a hidden row is announced to node holders and to nobody else.
                announce(PunishmentAnnouncement.revoked(settings.announceRevoke, lifted.type,
                        revokeView(lifted, lifted.targetName, payload.string("revokedBy", ""),
                                payload.string("reason", ""), lifted.silent, lifted.hidden,
                                settings),
                        System.currentTimeMillis()));
            }
        };
    }

    /**
     * Whether this instance is the one that announces, which is a fact about its role.
     *
     * <p><strong>The outermost Heimdall instance a player is connected through owns the
     * announcement.</strong> A {@link ServerRole#GATEKEEPER} proxy and a
     * {@link ServerRole#STANDALONE} server always announce; a {@link ServerRole#ENFORCER} backend
     * never does, silent or not.
     *
     * <p>Without that rule a proxied network announces everything twice: the proxy broadcasts to
     * everybody online, the bot fans {@code punish.apply} out to the backends, and each backend
     * broadcasts to the same players again. Nothing is lost by the backend staying quiet, because
     * every player it can see is connected through the proxy, which can see them too. The rule has
     * to be local and static rather than negotiated: a backend cannot know whether the proxy in
     * front of it runs Heimdall, and a network-wide election is a lot of machinery for one chat
     * line.
     *
     * <p>A network whose proxy does <em>not</em> run Heimdall is the case this costs. Those
     * backends resolve as {@code STANDALONE} rather than {@code ENFORCER} unless an operator has
     * said otherwise, so they keep announcing; see {@code ServerRole} for how the role resolves.
     */
    private static boolean announcesHere(ServerRole role) {
        return role != ServerRole.ENFORCER;
    }

    /**
     * Shows one line to everybody who is allowed to see it.
     *
     * <h2>The audience is computed on the server thread</h2>
     *
     * <p>Called from a command handler and from the tunnel's reading thread, and the second of
     * those is the problem. <strong>Bukkit's {@code Player#hasPermission} is not safe off the main
     * thread.</strong> It walks a permissible's attachment list, which the server, LuckPerms and
     * any other permissions plugin mutate on the main thread as attachments are added, recalculated
     * and removed, so an asynchronous read can see a half-rebuilt map: usually a wrong answer,
     * occasionally a {@code ConcurrentModificationException}. A wrong answer here means a silent
     * punishment shown to somebody who does not hold the node, which nothing logs and nobody
     * reports.
     *
     * <p>So the whole body hops through {@code PlatformFacade.mainThread()} once, and the roster
     * read, the permission checks and the sends all happen there. Once per announcement rather than
     * once per player, and on Bukkit the executor runs inline when it is already on the main thread,
     * so a moderator typing {@code /ban} sees no deferral at all.
     *
     * <p><strong>Velocity and BungeeCord do not need it</strong> and are unharmed by it. Velocity's
     * {@code PermissionSubject} is answered by a {@code PermissionFunction} the proxy treats as
     * safe from any thread - it has no main thread to speak of - and BungeeCord's
     * {@code CommandSender#hasPermission} reads a synchronised permission map. On both, the hop is
     * a task on the proxy's scheduler and costs a scheduling round.
     *
     * <p>The free side-effect is that the roster snapshot is no longer taken off-thread either,
     * which is the race {@code BukkitPlayerDirectory} retries around.
     *
     * <p>{@code null} is the ordinary answer for a punishment nothing is announced for, so it is
     * accepted here rather than guarded against at every call site.
     */
    private void announce(final PunishmentAnnouncement announcement) {
        final ModuleContext ctx = this.context;
        if (ctx == null || announcement == null) return;
        if (!announcesHere(ctx.platform().role())) return;
        // One hop, then everything: the roster read, the permission checks and the sends. See the
        // javadoc above for why the permission checks are what force it.
        ctx.platform().mainThread().execute(new Runnable() {
            @Override
            public void run() {
                deliver(ctx, announcement);
            }
        });
    }

    /** The body of {@link #announce}, on the server thread. */
    private static void deliver(ModuleContext ctx, PunishmentAnnouncement announcement) {
        Collection<PlayerHandle> online;
        try {
            online = ctx.platform().players().onlinePlayers();
        } catch (RuntimeException raced) {
            // The directory is allowed to throw rather than claim the server is empty (see
            // PlayerDirectory#onlinePlayers). A lost announcement is one chat line; the punishment
            // itself has already been applied and recorded.
            ctx.logger().debug(() -> "could not read the online list to announce a punishment: "
                    + raced);
            return;
        }
        Component line = announcement.message();
        for (PlayerHandle player : online) {
            boolean visible;
            try {
                visible = announcement.visibleTo(
                        player.hasPermission(PunishmentAnnouncement.NOTIFY_PERMISSION),
                        player.hasPermission(PunishmentAnnouncement.ADMIN_PERMISSION),
                        player.hasPermission(HiddenPunishments.PERMISSION));
            } catch (RuntimeException gone) {
                // Asking a player who left between the snapshot and the check. Silence is the
                // right answer: they are not online to be told.
                continue;
            }
            if (!visible) continue;
            try {
                player.sendMessage(line);
            } catch (RuntimeException gone) {
                // Somebody who left between the check and the send. The ordinary race, which
                // every handle already tolerates; this is the belt for a platform whose braces
                // slipped.
            }
        }
    }

    private void flushSoon() {
        ModuleContext ctx = this.context;
        if (ctx == null) return;
        flushAgain.set(true);
        ctx.executors().io().execute(new Runnable() {
            @Override
            public void run() {
                flushQueue();
            }
        });
    }

    /**
     * Uploads queued writes. A second call while one is in flight is remembered and run after,
     * rather than dropped.
     */
    void flushQueue() {
        if (!flushing.compareAndSet(false, true)) {
            flushAgain.set(true);
            return;
        }
        try {
            do {
                flushAgain.set(false);
                flushQueueLocked();
            } while (flushAgain.get());
        } finally {
            flushing.set(false);
        }
        if (flushAgain.get()) {
            flushQueue();
        }
    }

    private void flushQueueLocked() {
        ModuleContext ctx = this.context;
        PunishmentOutbox box = this.outbox;
        if (ctx == null || box == null || box.isEmpty() || !ctx.api().isUsable()) return;
        boolean uploaded = false;
        List<PunishmentOutbox.Entry> pending = box.snapshot();
        for (int i = 0; i < pending.size(); i++) {
            PunishmentOutbox.Entry entry = pending.get(i);
            try {
                if ("issue".equals(entry.op)) {
                    Payload result = ctx.api().issuePunishment(entry.payload)
                            .get(ctx.api().settings().overallTimeoutMs(), TimeUnit.MILLISECONDS);
                    // Taken before the id is remembered: a warn shown while this upload was in
                    // flight was marked on the queued copy, and the bot has the unmarked one.
                    PunishmentOutbox.Entry taken = box.take(entry.opId);
                    rememberIssuedId(entry.payload, result);
                    if (taken != null && taken.payload.bool("delivered", false)
                            && !entry.payload.bool("delivered", false)) {
                        String id = issuedIdOf(result);
                        if (!id.isEmpty()) {
                            enqueue(OP_DELIVERED, OP_DELIVERED + "-" + id, System.currentTimeMillis(),
                                    Payload.builder().put("id", id).build());
                            flushAgain.set(true);
                        }
                    }
                    if (!isHookWrite(entry)) uploaded = true;
                } else if ("revoke".equals(entry.op)) {
                    Payload result = ctx.api().revokePunishment(entry.payload)
                            .get(ctx.api().settings().overallTimeoutMs(), TimeUnit.MILLISECONDS);
                    if (result != null && result.intValue("revoked", 1) == 0) {
                        box.remove(entry.opId);
                        continue;
                    }
                    box.remove(entry.opId);
                    if (!isHookWrite(entry)) uploaded = true;
                } else if (OP_DELIVERED.equals(entry.op)) {
                    ctx.api().markWarnDelivered(entry.payload.string("id", ""))
                            .get(ctx.api().settings().overallTimeoutMs(), TimeUnit.MILLISECONDS);
                    box.remove(entry.opId);
                } else {
                    box.remove(entry.opId);
                }
            } catch (Exception e) {
                Throwable cause = e instanceof ExecutionException && e.getCause() != null
                        ? e.getCause()
                        : e;
                if (OP_DELIVERED.equals(entry.op) && isRefusedAcknowledgement(cause)) {
                    // A bot older than the route, or a warn it no longer has. An acknowledgement
                    // is only ever an improvement on today, so it is not worth holding.
                    box.remove(entry.opId);
                    continue;
                }
                if ("hook".equals(entry.payload.string("source", "")) && isPermanentRefusal(cause)) {
                    // LiteBans already applied it, and the bot will never take this mirror of it
                    // (a row it cannot store, say). Holding it would retry it every few seconds
                    // forever; it was dropped outright before the bridge used the outbox.
                    ctx.logger().warn("punishment outbox dropped LiteBans " + entry.op + " "
                            + entry.opId + ", which the bot refused: " + cause.getMessage());
                    box.remove(entry.opId);
                    continue;
                }
                if (isGone(cause)) {
                    ctx.logger().warn("punishment outbox dropped " + entry.op + " " + entry.opId
                            + " (already gone): " + cause.getMessage());
                    box.remove(entry.opId);
                    continue;
                }
                if (cause instanceof ApiError) {
                    ctx.logger().debug(() -> "punishment outbox holding " + entry.opId
                            + ": " + cause.getMessage());
                    continue;
                }
                ctx.logger().debug(() -> "punishment outbox upload deferred: " + cause.getMessage());
                break;
            }
        }
        if (uploaded) {
            sync(true);
        }
    }

    /**
     * A write the LiteBans hook queued. It changes nothing this server enforces from its mirror
     * (LiteBans enforces it, or the bot's fan-out brings it back), so it does not need the full
     * sync a native write does, which on a busy server would be one per LiteBans action.
     */
    private static boolean isHookWrite(PunishmentOutbox.Entry entry) {
        return "hook".equalsIgnoreCase(entry.payload.string("source", ""));
    }

    /**
     * Drop only when the bot says that selector is already gone. HMAC 401, 400, 403 and 5xx hold
     * the row so a later successful flush can still send it, and so a following ETag GET cannot
     * resurrect a local unban.
     */
    static boolean isGone(Throwable cause) {
        if (!(cause instanceof ApiError)) {
            return false;
        }
        ApiError error = (ApiError) cause;
        if (error.httpStatus() != 404) {
            return false;
        }
        String code = error.code() == null ? "" : error.code().toUpperCase(Locale.ROOT);
        String message = error.getMessage() == null ? "" : error.getMessage().toLowerCase(Locale.ROOT);
        return code.contains("NOT_FOUND")
                || message.contains("not found")
                || message.contains("no active")
                || message.contains("gone");
    }

    /**
     * A 4xx answer to a warn acknowledgement, which no retry will change: a bot older than the
     * route answers 404, or 403 where the token's scope does not list it. A timeout or a rate limit
     * is not one.
     */
    static boolean isRefusedAcknowledgement(Throwable cause) {
        if (!(cause instanceof ApiError)) return false;
        int status = ((ApiError) cause).httpStatus();
        return status >= 400 && status < 500 && status != 408 && status != 429;
    }

    /**
     * A refusal of the row itself, which no retry will change. Unlike
     * {@link #isRefusedAcknowledgement}, 401 and 403 are held: they are this server's credentials
     * or scope, which an operator fixes, and the row should still go up once they have.
     */
    static boolean isPermanentRefusal(Throwable cause) {
        if (!isRefusedAcknowledgement(cause)) return false;
        int status = ((ApiError) cause).httpStatus();
        return status != 401 && status != 403;
    }

    private void rememberIssuedId(Payload request, Payload result) {
        if (mirror == null || result == null) return;
        String id = issuedIdOf(result);
        if (id.isEmpty()) return;
        // A warn the LiteBans hook mirrored is LiteBans' own. Naming the warn this server holds
        // after it would have the next showing acknowledge the wrong row.
        if ("warn".equals(request.string("type", ""))
                && "hook".equalsIgnoreCase(request.string("source", ""))) {
            return;
        }
        ActivePunishment local = new ActivePunishment();
        local.id = id;
        local.type = request.string("type", result.string("type", ""));
        local.targetUuid = request.string("targetUuid", result.string("targetUuid", null));
        local.targetName = request.string("targetName", result.string("targetName", null));
        local.ipDigest = request.string("ipDigest", result.string("ipDigest", null));
        local.reason = request.string("reason", result.string("reason", ""));
        local.silent = request.bool("silent", false);
        local.hidden = request.bool("hidden", false);
        if (local.type.isEmpty() || "kick".equals(local.type)) return;
        String key = keyFor(local);
        if (key == null) return;
        ActivePunishment existing = mirror.get(key);
        // Only the row this upload was standing in for: its local id, which a replay after a
        // restart gives it too. Anything else at the key arrived from the bot since, a newer
        // punishment with its own id, and renaming it would have its next acknowledgement name
        // this row instead.
        String opId = request.string("opId", "");
        boolean standIn = existing != null && existing.id != null && !opId.isEmpty()
                && existing.id.equals(LOCAL_ID_PREFIX + opId);
        // The player may have seen this mute's screen under its stand-in id; it is the same mute,
        // whether or not an echo already replaced the stand-in in the mirror.
        if ("mute".equals(local.type) && local.targetUuid != null && !opId.isEmpty()) {
            muteAlsoKnownAs(parseUuid(local.targetUuid), LOCAL_ID_PREFIX + opId, id);
        }
        if (standIn) {
            existing.id = id;
            mirror.record(key, existing);
        }
    }

    private static String issuedIdOf(Payload result) {
        if (result == null) return "";
        String id = result.string("id", "");
        return id.isEmpty() ? result.string("_id", "") : id;
    }

    /** Package-private for tests, which drive the poll instead of waiting five minutes for it. */
    void sync(boolean force) {
        final ModuleContext ctx = this.context;
        final MirrorStore<ActivePunishment> store = this.mirror;
        if (ctx == null || store == null || !ctx.api().isUsable()) return;
        if (!force && lastSyncAt != 0
                && clock.getAsLong() - lastSyncAt < TimeUnit.MINUTES.toMillis(4)) {
            return;
        }
        final String etag = syncedSinceStart ? store.lastEtag() : null;
        ctx.api().punishmentSync(etag).whenComplete((data, failure) -> {
            if (failure != null) {
                // The mirror is left as it is, and keeps enforcing: it has no timed expiry.
                ctx.logger().debug(() -> "punishment sync failed; the mirror is unchanged ("
                        + store.stats() + "): " + failure.getMessage());
                return;
            }
            if (data == null) {
                // A 304: the bot's set is still the one this mirror's ETag names, so every row
                // held is confirmed, exactly as a reconcile of the same set would. Only when the
                // tag sent is still the one held: if the mirror dropped it meanwhile, this answer
                // is about a set the mirror no longer has, and the next poll pulls in full.
                if (etag == null || !etag.equals(store.lastEtag())) return;
                int renewed = store.confirmUnchanged();
                lastSyncAt = clock.getAsLong();
                ctx.logger().debug(() -> "punishments unchanged since the last sync; "
                        + renewed + " confirmed (" + store.stats() + ")");
                return;
            }
            try {
                java.util.Map<String, ActivePunishment> authoritative =
                        new java.util.LinkedHashMap<String, ActivePunishment>();
                for (Payload row : data.children("punishments")) {
                    ActivePunishment p = fromPayload(row);
                    if (p == null || "kick".equals(p.type)) continue;
                    String key = keyFor(p);
                    if (key == null) continue;
                    ActivePunishment existing = store.get(key);
                    if (existing != null) {
                        if (p.issuedAt == null || p.issuedAt.isEmpty()) {
                            p.issuedAt = existing.issuedAt;
                        }
                        if (p.issuedByName == null || p.issuedByName.isEmpty()) {
                            p.issuedByName = existing.issuedByName;
                        }
                    }
                    authoritative.put(key, p);
                }
                store.reconcile(authoritative);
                proxyShowsWarns = data.bool("proxyShowsWarns", false);
                syncedSinceStart = true;
                String hash = data.string("hash", "");
                if (!hash.isEmpty()) {
                    store.setLastEtag(hash);
                }
                lastSyncAt = clock.getAsLong();
                replayPendingWrites();
                rememberMirrorNames();
            } catch (RuntimeException e) {
                ctx.logger().error("punishment sync apply failed", e);
            }
        });
    }

    /**
     * Shows a warn this server just issued to its player, when they are online here and this is
     * the server that shows warns. The caller uploads it as delivered; nothing is acknowledged
     * separately, because the warn has no id the bot knows yet.
     */
    private boolean showWarnNow(String uuid, ActivePunishment warn, PunishmentSettings settings) {
        if (uuid == null || context == null || !showsWarns()) return false;
        PlayerHandle player = context.platform().players().byUuid(parseUuid(uuid)).orElse(null);
        if (player == null) return false;
        player.sendMessage(render(warn, settings));
        return true;
    }

    private void applyLive(String uuid, ActivePunishment punishment, PunishmentSettings settings) {
        if (uuid == null || context == null || punishment == null) return;
        PlayerHandle player = context.platform().players().byUuid(parseUuid(uuid)).orElse(null);
        if (player == null) return;
        if ("warn".equals(punishment.type)) {
            if (!showsWarns()) return;
            player.sendMessage(render(punishment, settings));
            warnShown(punishment);
            return;
        }
        if ("mute".equals(punishment.type)) {
            // Only where mutes are enforced: a proxy cannot cancel signed chat, so the backend
            // the player is on is the one that tells them, once, and then refuses their messages.
            // And only when Heimdall is the one refusing their messages: in hook mode LiteBans
            // enforces the mute and has told them itself.
            if (context.platform().role() == ServerRole.GATEKEEPER || !settings.replaceMode()) return;
            if (punishment.expired(System.currentTimeMillis())) return;
            if (markMuteShown(player.uuid(), punishment)) {
                player.sendMessage(render(punishment, settings));
            }
            return;
        }
        if ("freeze".equals(punishment.type)) {
            // Where they are playing: a backend, or a server with no proxy. The proxy would only
            // say it a second time.
            if (context.platform().role() == ServerRole.GATEKEEPER) return;
            if (punishment.expired(System.currentTimeMillis())) return;
            if (!settings.replaceMode() && !settings.hookMode()) return;
            player.sendMessage(render(punishment, settings));
            return;
        }
        if (!"ban".equals(punishment.type) && !"ipban".equals(punishment.type)
                && !"kick".equals(punishment.type)) {
            return;
        }
        ServerRole role = context.platform().role();
        if (role == ServerRole.ENFORCER && !"kick".equals(punishment.type)) {
            return;
        }
        // Heimdall is removing them, whichever of the three it is: not a logout. A backend never
        // acts on a quit, so it keeps no record.
        if (role != ServerRole.ENFORCER && activeFreeze(player.uuid()) != null) {
            frozen.noteKicked(player.uuid(), System.currentTimeMillis(), true, null);
        }
        player.kick(render(punishment, settings));
    }

    private void lookup(final CommandSource source, final String type, final List<String> args) {
        if ("banlist".equals(type)) {
            showBanlist(source);
            return;
        }
        if ("iphistory".equals(type)) {
            showIpHistory(source, args);
            return;
        }
        if ("dupeip".equals(type)) {
            showDupeip(source, args);
            return;
        }
        if (args.isEmpty()) {
            source.sendMessage(Msg.legacy("§cUsage: /" + type + " <player>"));
            return;
        }
        final String target = args.get(0);
        if ("staffhistory".equals(type)) {
            showStaffHistory(source, target);
            return;
        }
        PlayerHandle online = context.platform().players().byName(target).orElse(null);
        if (online != null) {
            showHistory(source, online.uuid().toString(), online.name());
            return;
        }
        LastIpStore.PlayerIps seen = lastIps == null ? null : lastIps.byName(target);
        if (seen != null) {
            showHistory(source, seen.uuid, seen.name);
            return;
        }
        source.sendMessage(Msg.legacy("§eResolving §f" + target + "§e..."));
        context.api().resolveName(target).whenComplete((resolved, failure) -> {
            if (failure != null || resolved == null) {
                ActivePunishment local = findByName(target, new String[] {"ban", "ipban", "mute", "warn"});
                if (local != null) {
                    showHistory(source, local.targetUuid, local.targetName);
                    return;
                }
                source.sendMessage(Msg.legacy("§cCould not resolve §f" + target));
                return;
            }
            showHistory(source, resolved.uuid(), resolved.username());
        });
    }

    /**
     * {@code /history}: the bot's full record when it is reachable, this instance's mirror when it
     * is not.
     *
     * <p>Hidden rows are gated twice on purpose. {@code includeHidden} asks the bot for them, and
     * {@link #visibleRows} drops any that come back anyway. The second check is not redundant: a
     * bot that has not shipped this feature ignores the parameter and answers with everything, and
     * the plugin is the side that knows whether this player holds the node.
     */
    private void showHistory(final CommandSource source, final String uuid, final String name) {
        final boolean seeHidden = maySeeHidden(source);
        final List<String> lines = new ArrayList<String>();
        lines.add("§6History for §f" + name);
        if (context.api().isUsable()) {
            context.api().playerPunishments(uuid, seeHidden).whenComplete((data, failure) -> {
                if (failure != null || data == null) {
                    source.sendMessage(Msg.legacy(joinLines(localHistory(uuid, name, seeHidden))));
                    return;
                }
                List<Payload> rows = visibleRows(data.children("punishments"), seeHidden);
                if (rows.isEmpty()) {
                    source.sendMessage(Msg.legacy(joinLines(localHistory(uuid, name, seeHidden))));
                    return;
                }
                for (int i = 0; i < rows.size() && i < 20; i++) {
                    lines.add(formatRow(rows.get(i)));
                }
                source.sendMessage(Msg.legacy(joinLines(lines)));
            });
            return;
        }
        source.sendMessage(Msg.legacy(joinLines(localHistory(uuid, name, seeHidden))));
    }

    /** The bot's rows a given reader may see. An absent {@code hidden} means not hidden. */
    static List<Payload> visibleRows(List<Payload> rows, boolean seeHidden) {
        if (seeHidden || rows == null) return rows;
        List<Payload> out = new ArrayList<Payload>();
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).bool("hidden", false)) continue;
            out.add(rows.get(i));
        }
        return out;
    }

    private List<String> localHistory(String uuid, String name, boolean seeHidden) {
        List<String> lines = new ArrayList<String>();
        lines.add("§6History for §f" + name + " §8(local mirror)");
        List<ActivePunishment> found = activeOf(uuid, new String[] {"ban", "ipban", "mute", "warn"});
        int shown = 0;
        for (int i = 0; i < found.size(); i++) {
            if (found.get(i).hidden && !seeHidden) continue;
            lines.add(formatLocal(found.get(i)));
            shown++;
        }
        if (shown == 0) {
            lines.add("§7No active punishments on this instance.");
        }
        return lines;
    }

    private void showBanlist(CommandSource source) {
        final boolean seeHidden = maySeeHidden(source);
        List<String> lines = new ArrayList<String>();
        lines.add("§6Active bans");
        int n = 0;
        if (mirror != null) {
            for (String key : mirror.keys()) {
                ActivePunishment p = mirror.get(key);
                if (p == null || p.expired(System.currentTimeMillis())) continue;
                if (!"ban".equals(p.type) && !"ipban".equals(p.type)) continue;
                if (p.hidden && !seeHidden) continue;
                lines.add(formatLocal(p));
                n++;
            }
        }
        if (n == 0) {
            lines.add("§7None on this instance.");
        }
        source.sendMessage(Msg.legacy(joinLines(lines)));
        final int localCount = n;
        if (context.api().isUsable()) {
            // The network-wide count answers what this reader may see, not what exists: counting
            // hidden bans for somebody who cannot list them would tell them a hidden ban is there,
            // which is the one thing hiding it was for.
            context.api().listPunishments("ban", null, Boolean.TRUE, seeHidden)
                    .whenComplete((data, failure) -> {
                if (failure != null || data == null) return;
                int extra = visibleRows(data.children("punishments"), seeHidden).size();
                if (extra > localCount) {
                    source.sendMessage(Msg.legacy("§7Bot lists " + extra + " active bans network-wide."));
                }
            });
        }
    }

    private void showStaffHistory(final CommandSource source, final String staff) {
        final boolean seeHidden = maySeeHidden(source);
        if (!context.api().isUsable()) {
            source.sendMessage(Msg.legacy("§eStaff history needs the bot. Showing local issued-by matches."));
            List<String> lines = new ArrayList<String>();
            lines.add("§6Staff history for §f" + staff + " §8(local)");
            int n = 0;
            if (mirror != null) {
                for (String key : mirror.keys()) {
                    ActivePunishment p = mirror.get(key);
                    if (p == null || p.issuedByName == null) continue;
                    if (!staff.equalsIgnoreCase(p.issuedByName)) continue;
                    if (p.hidden && !seeHidden) continue;
                    lines.add(formatLocal(p));
                    n++;
                }
            }
            if (n == 0) lines.add("§7None on this instance.");
            source.sendMessage(Msg.legacy(joinLines(lines)));
            return;
        }
        context.api().listPunishments(null, null, null, seeHidden).whenComplete((data, failure) -> {
            List<String> lines = new ArrayList<String>();
            lines.add("§6Staff history for §f" + staff);
            int n = 0;
            if (data != null) {
                for (Payload row : visibleRows(data.children("punishments"), seeHidden)) {
                    String by = row.string("issuedByName", "");
                    if (!staff.equalsIgnoreCase(by)) continue;
                    lines.add(formatRow(row));
                    n++;
                    if (n >= 20) break;
                }
            }
            if (n == 0) lines.add("§7No matching punishments.");
            source.sendMessage(Msg.legacy(joinLines(lines)));
        });
    }

    private void showDupeip(CommandSource source, List<String> args) {
        if (args.isEmpty()) {
            source.sendMessage(Msg.legacy("§cUsage: /dupeip <player>"));
            return;
        }
        LastIpStore ips = lastIps;
        if (ips == null) {
            source.sendMessage(Msg.legacy("§e/dupeip reads this proxy's last-address file. "
                    + "Run it on the gatekeeper or a standalone server."));
            return;
        }
        String target = args.get(0);
        String uuid = ips.uuidByName(target);
        if (uuid == null) {
            PlayerHandle online = context.platform().players().byName(target).orElse(null);
            if (online != null) {
                uuid = online.uuid().toString();
            }
        }
        // altsOf and nothing else: an account is not its own alt, and the rows come back as copies
        // taken under the store's monitor, so a login landing mid-scan cannot be read half-written.
        // The old code held a live PlayerIps across three field reads and counted the target among
        // its own alts, so /dupeip Steve answered "Steve, Alex" while the tunnel said one.
        LastIpStore.Alts found = uuid == null ? null : ips.altsOf(uuid, DUPEIP_ALT_LIMIT);
        if (found == null || !found.addressKnown) {
            source.sendMessage(Msg.legacy("§eNo last address recorded for §f" + target));
            return;
        }
        List<String> names = new ArrayList<String>();
        for (int i = 0; i < found.rows.size(); i++) {
            LastIpStore.Alt alt = found.rows.get(i);
            if (alt.name != null) {
                names.add(alt.name);
            }
        }
        source.sendMessage(Msg.legacy("§6Accounts sharing §f" + target + "§6's last address §7("
                + names.size() + (found.truncated ? "+" : "") + ")"));
        if (names.isEmpty()) {
            source.sendMessage(Msg.legacy("§7None recorded."));
        } else {
            source.sendMessage(Msg.legacy("§7 " + joinNames(names)));
        }
    }

    private void showIpHistory(CommandSource source, List<String> args) {
        if (lastIps == null) {
            source.sendMessage(Msg.legacy("§e/iphistory is local to the proxy and standalone. "
                    + "Enforcer backends do not store addresses."));
            return;
        }
        if (args.isEmpty()) {
            source.sendMessage(Msg.legacy("§cUsage: /iphistory <player>"));
            return;
        }
        LastIpStore.PlayerIps player = lastIps.byName(args.get(0));
        if (player == null) {
            PlayerHandle online = context.platform().players().byName(args.get(0)).orElse(null);
            if (online != null) player = lastIps.get(online.uuid().toString());
        }
        if (player == null) {
            source.sendMessage(Msg.legacy("§eNo address history for §f" + args.get(0)));
            return;
        }
        List<String> lines = new ArrayList<String>();
        lines.add("§6Address history for §f" + (player.name == null ? args.get(0) : player.name));
        for (int i = player.history.size() - 1; i >= 0; i--) {
            LastIpStore.Sighting sight = player.history.get(i);
            lines.add("§7 - §f" + LastIpStore.obfuscate(sight.ip) + " §8" + Instant.ofEpochMilli(sight.seenAt));
        }
        source.sendMessage(Msg.legacy(joinLines(lines)));
    }

    private String lastIpOf(String uuid) {
        if (lastIps == null) return null;
        LastIpStore.PlayerIps row = lastIps.get(uuid);
        return row == null ? null : row.lastIp;
    }

    private List<ActivePunishment> activeOf(String uuid, String[] types) {
        List<ActivePunishment> out = new ArrayList<ActivePunishment>();
        if (mirror == null || uuid == null) return out;
        long now = System.currentTimeMillis();
        for (int i = 0; i < types.length; i++) {
            ActivePunishment p = mirror.get(types[i] + ":" + uuid);
            if (p != null && !p.expired(now)) out.add(p);
        }
        if (java.util.Arrays.asList(types).contains("ipban")) {
            for (String key : mirror.keys()) {
                if (!key.startsWith("ipban:")) continue;
                ActivePunishment p = mirror.get(key);
                if (p != null && uuid.equalsIgnoreCase(p.targetUuid) && !p.expired(now)
                        && !out.contains(p)) {
                    out.add(p);
                }
            }
        }
        return out;
    }

    private ActivePunishment latestActive(String uuid) {
        List<ActivePunishment> all = activeOf(uuid, new String[] {"ban", "ipban", "mute", "warn"});
        ActivePunishment best = null;
        for (int i = 0; i < all.size(); i++) {
            ActivePunishment p = all.get(i);
            if (best == null || p.issuedAtMillis() >= best.issuedAtMillis()) {
                best = p;
            }
        }
        return best;
    }

    private ActivePunishment findByName(String name, String[] types) {
        if (mirror == null || name == null) return null;
        for (String key : mirror.keys()) {
            ActivePunishment p = mirror.get(key);
            if (p == null || p.targetName == null) continue;
            if (!name.equalsIgnoreCase(p.targetName)) continue;
            for (int i = 0; i < types.length; i++) {
                if (types[i].equals(p.type)) return p;
            }
        }
        return null;
    }

    /**
     * Queues a write the LiteBans bridge saw, so it reaches the bot even when the bot is
     * unreachable right now. Returns {@code false} when this module is not enabled and has no
     * outbox, for the bridge to fall back on.
     */
    boolean queueHookWrite(String op, Payload body) {
        if (outbox == null || context == null || body == null) return false;
        String opId = body.string("opId", "");
        if (opId.isEmpty()) return false;
        enqueue(op, opId, body.longValue("issuedAt", System.currentTimeMillis()), body);
        flushSoon();
        return true;
    }

    private void enqueue(String op, String opId, long issuedAt, Payload payload) {
        PunishmentOutbox box = this.outbox;
        if (box == null) return;
        String serverId = "";
        try {
            serverId = context.api().settings().serverId();
        } catch (RuntimeException ignored) {
            serverId = "";
        }
        box.enqueue(new PunishmentOutbox.Entry(opId, issuedAt, serverId, op, payload));
    }

    /**
     * Re-applies unacked outbox rows onto the mirror after an ETag pull, so a local unban cannot
     * be resurrected by a stale full snapshot while the revoke is still queued.
     */
    void replayPendingWrites() {
        MirrorStore<ActivePunishment> store = this.mirror;
        PunishmentOutbox box = this.outbox;
        if (store == null || box == null) return;
        List<PunishmentOutbox.Entry> pending = box.snapshot();
        for (int i = 0; i < pending.size(); i++) {
            PunishmentOutbox.Entry entry = pending.get(i);
            if ("issue".equals(entry.op)) {
                ActivePunishment local = fromPayload(entry.payload);
                if (local == null || "kick".equals(local.type)) continue;
                // A warn already shown here is not one to show again, and one the LiteBans hook
                // queued is LiteBans' to show.
                if ("warn".equals(local.type) && (entry.payload.bool("delivered", false)
                        || "hook".equalsIgnoreCase(entry.payload.string("source", "")))) {
                    continue;
                }
                // The queued body has no id of its own until the bot answers. Give it the same
                // stand-in a fresh issue gets, so its upload's answer renames it and a warn shown
                // before then is acknowledged against this queued write, not against "".
                if (local.id == null || local.id.isEmpty()) local.id = LOCAL_ID_PREFIX + entry.opId;
                String key = keyFor(local);
                if (key != null) {
                    store.record(key, local);
                }
            } else if ("revoke".equals(entry.op)) {
                evictFromPayload(entry.payload);
            } else if (OP_DELIVERED.equals(entry.op)) {
                // Shown, and the bot not told yet: a full snapshot from before it hears put the
                // warn back.
                String id = entry.payload.string("id", "");
                for (String key : store.keys()) {
                    if (!key.startsWith("warn:")) continue;
                    ActivePunishment held = store.get(key);
                    if (held != null && sameId(held.id, id)) store.evict(key);
                }
            }
        }
    }

    /**
     * Undoes one queued revoke against the mirror, after a full snapshot put its row back.
     *
     * <p>Does not touch the revoke-candidacy index, and does not need to: the only caller is
     * {@link #replayPendingWrites}, which a sync runs immediately before rebuilding the whole
     * index from the reconciled mirror. A revoke payload carries no target name to index with
     * either.
     */
    private void evictFromPayload(Payload payload) {
        if (mirror == null || payload == null) return;
        String type = payload.string("type", "");
        String uuid = payload.string("targetUuid", "");
        String digest = payload.string("ipDigest", "");
        if ("ipban".equals(type) && !digest.isEmpty()) {
            mirror.evict("ipban:" + digest);
        } else if (!uuid.isEmpty() && !type.isEmpty()) {
            mirror.evict(type + ":" + uuid);
        }
    }

    private Verdict geoDeny(String ip, PunishmentSettings settings) {
        GeoCountryLookup lookup = this.geo;
        if (lookup == null || !lookup.ready() || mirror == null) return null;
        String country = lookup.countryOf(ip);
        if (country == null || country.isEmpty()) return null;
        ActivePunishment geoBan = mirror.get("geo:" + country.toUpperCase(Locale.ROOT));
        if (geoBan != null && !geoBan.expired(System.currentTimeMillis())) {
            return Verdict.deny(render(geoBan, settings));
        }
        return null;
    }

    private Verdict subnetDeny(String ip, PunishmentSettings settings) {
        if (mirror == null) return null;
        long now = System.currentTimeMillis();
        for (String key : mirror.keys()) {
            if (!key.startsWith("subnet:")) continue;
            ActivePunishment p = mirror.get(key);
            if (p == null || p.expired(now)) continue;
            if (Cidr.matches(p.cidr, ip)) {
                return Verdict.deny(render(p, settings));
            }
        }
        return null;
    }

    public boolean isFrozen(UUID uuid) {
        return activeFreeze(uuid) != null;
    }

    /**
     * The freeze this server enforces on a player, or null.
     *
     * <p>Only in hook and replace mode. Offenses-only enforces nothing natively, and a freeze
     * that outlived a switch to it would otherwise hold the player with no in-game command left
     * to release them, since both /hd unfreeze and /mc-punish are off in that mode.
     */
    private ActivePunishment activeFreeze(UUID uuid) {
        ModuleContext ctx = this.context;
        if (ctx == null || !PunishmentSettings.freezesEnforced(ctx.config())) return null;
        return activeFor("freeze", uuid);
    }

    /**
     * A player was kicked off the network by something other than Heimdall. The platforms call
     * this from their own kick events, and only for a kick that ends the connection (not one that
     * moves the player to a fallback server). It changes what staff are told, "was kicked" rather
     * than "logged out", and nothing else: the logout ban still holds, because a player can
     * provoke a kick to get out of a check.
     */
    public void noteKicked(UUID uuid) {
        noteKicked(uuid, null);
    }

    /**
     * {@link #noteKicked(UUID)} from a proxy, which can say how to ping the server the kick came
     * from. A logout ban held for the kick is only fired if that server still answers.
     */
    public void noteKicked(UUID uuid, ServerProbe server) {
        ModuleContext ctx = this.context;
        if (uuid == null || ctx == null || activeFreeze(uuid) == null) return;
        // A backend never acts on a quit, so a record there would only wait to be pruned.
        if (ctx.platform().role() == ServerRole.ENFORCER) return;
        final FrozenPlayers.KickRecord kick =
                frozen.noteKicked(uuid, System.currentTimeMillis(), false, server);
        if (kick == null || server == null) return;
        // Asked again just before a ban fires, but by then a server that restarted quickly is
        // back up. A few seconds after the kick, one that went down is still down.
        final ServerProbe probe = server;
        final ModuleContext here = ctx;
        ctx.scheduleOnce(new Runnable() {
            @Override
            public void run() {
                ping(here, probe, new java.util.function.Consumer<Boolean>() {
                    @Override
                    public void accept(Boolean up) {
                        if (!up.booleanValue()) kick.serverDown = true;
                    }
                });
            }
        }, FrozenPlayers.EARLY_PING_MS);
    }

    /**
     * A Heimdall kick for a frozen player who is already gone. On a network the backend can carry
     * the kick out before this proxy hears of it, so the proxy saw a kick it could not place and
     * held a logout ban; this is that kick, and the ban is called off.
     */
    private void waiveForHeimdallKick(ActivePunishment kick) {
        ModuleContext ctx = this.context;
        UUID uuid = parseUuid(kick.targetUuid);
        if (ctx == null || uuid == null) return;
        if (ctx.platform().players().byUuid(uuid).isPresent()) return;
        FrozenPlayers.Waiver waiver = frozen.waiveForHeimdallKick(uuid, System.currentTimeMillis());
        // Before anything was held, staff have been told nothing yet, and the departure's own
        // notice will say they were kicked and are not being banned.
        if (waiver != FrozenPlayers.Waiver.CALLED_OFF) return;
        ActivePunishment freeze = activeFreeze(uuid);
        boolean hidden = freeze != null && freeze.hidden;
        String name = kick.targetName == null ? uuid.toString() : kick.targetName;
        ctx.logger().info("Not banning " + name + " for leaving while frozen: the kick was"
                + " Heimdall's");
        final Component alert = FrozenPlayers.kickWaivedAlert(name, hidden);
        final boolean hiddenAlert = hidden;
        final UUID target = uuid;
        final ModuleContext here = ctx;
        ctx.platform().mainThread().execute(new Runnable() {
            @Override
            public void run() {
                FrozenPlayers.tellStaff(onlineOrNull(here), alert, hiddenAlert, target);
            }
        });
    }

    /**
     * A command the proxy itself would run, typed by a frozen player: refused, and the player told.
     *
     * <p>A backend refuses every command a frozen player types, but a command the proxy owns never
     * reaches a backend. {@code /server} and every lobby or hub command are proxy commands, so
     * without this a frozen player could walk off to another server, where nothing about the freeze
     * stops them talking to anyone. The proxy listeners call this for proxy-owned commands only:
     * a command bound for a backend is the backend's to refuse.
     *
     * <p>Server switches themselves are left alone on purpose. Staff moving a frozen player with a
     * send command, and the proxy's own fallback when a backend goes down, are both switches the
     * player did not ask for, and refusing the fallback would disconnect a frozen player for a
     * server crash and start the logout ban on them.
     *
     * @return true when the command is refused
     */
    public boolean refuseFrozenProxyCommand(UUID uuid) {
        if (!isFrozen(uuid)) return false;
        ModuleContext ctx = this.context;
        if (ctx != null) {
            PlayerHandle player = ctx.platform().players().byUuid(uuid).orElse(null);
            if (player != null) {
                try {
                    player.sendMessage(FrozenPlayers.commandRefused());
                } catch (RuntimeException gone) {
                    // Left in the meantime: the command is refused all the same.
                }
            }
        }
        return true;
    }

    public boolean isMuted(UUID uuid) {
        return activeFor("mute", uuid) != null;
    }

    /** Whether the active mute on this player is a hidden one. False when there is no mute. */
    public boolean isMuteHidden(UUID uuid) {
        ActivePunishment mute = activeFor("mute", uuid);
        return mute != null && mute.hidden;
    }

    /**
     * The active, unexpired punishment of a UUID-keyed {@code type} ({@code ban}, {@code mute},
     * {@code freeze}, {@code warn}) on {@code uuid}, or {@code null}; also {@code null} while the
     * module is disabled.
     *
     * <p>A read of the in-memory mirror and nothing else, so it is safe from any thread, chat
     * threads included. The public {@code HeimdallPunishments} API answers through this. The row
     * returned is the mirror's own: read it, never change it.
     */
    public ActivePunishment activeFor(String type, UUID uuid) {
        MirrorStore<ActivePunishment> current = mirror;
        if (uuid == null || type == null || current == null) return null;
        ActivePunishment found = current.get(type + ":" + uuid);
        return found == null || found.expired(System.currentTimeMillis()) ? null : found;
    }

    public void notifyStaff(String line) {
        notifyStaff(line, false);
    }

    /**
     * A staff notice about something a punished player did.
     *
     * <p>{@code hiddenOnly} narrows the audience to holders of
     * {@link HiddenPunishments#PERMISSION}, and it has to, because the notice names the player and
     * the punishment together: "Steve tried to edit a sign while muted" tells every mute-node
     * holder that Steve is muted, which is the one fact a hidden mute keeps from them. The mute
     * node is not the hidden node and {@code heimdall.admin} does not imply it.
     */
    public void notifyStaff(String line, boolean hiddenOnly) {
        ModuleContext ctx = this.context;
        if (ctx == null || line == null) return;
        Component message = Msg.legacy(line);
        for (PlayerHandle player : ctx.platform().players().onlinePlayers()) {
            boolean allowed = hiddenOnly
                    ? player.hasPermission(HiddenPunishments.PERMISSION)
                    : player.hasPermission("heimdall.punishments.mute")
                            || player.hasPermission("heimdall.admin");
            if (allowed) {
                player.sendMessage(message);
            }
        }
    }

    /**
     * Login looks up {@code ipban:<hmac>}. A digest-less ipban must not be stored under the UUID
     * or the gate can never hit it, and every player would share that miss.
     */
    static String keyFor(ActivePunishment p) {
        if (p == null || p.type == null || p.type.isEmpty()) return null;
        if ("ipban".equals(p.type)) {
            if (p.ipDigest == null || p.ipDigest.isEmpty()) return null;
            return "ipban:" + p.ipDigest;
        }
        if ("geo".equals(p.type)) {
            String cc = p.country != null && !p.country.isEmpty() ? p.country : p.targetName;
            if (cc == null || cc.isEmpty()) return null;
            return "geo:" + cc.toUpperCase(Locale.ROOT);
        }
        if ("subnet".equals(p.type)) {
            String cidr = Cidr.canonical(p.cidr != null && !p.cidr.isEmpty() ? p.cidr : p.targetName);
            if (cidr.isEmpty()) return null;
            p.cidr = cidr;
            return "subnet:" + cidr;
        }
        if (p.targetUuid == null || p.targetUuid.isEmpty()) return null;
        return p.type + ":" + p.targetUuid;
    }

    static ActivePunishment fromPayload(Payload payload) {
        ActivePunishment p = new ActivePunishment();
        p.id = payload.string("id", "");
        if (p.id.isEmpty()) p.id = payload.string("_id", "");
        p.type = payload.string("type", "");
        p.targetUuid = payload.string("targetUuid", null);
        p.targetName = payload.string("targetName", null);
        p.ipDigest = payload.string("ipDigest", null);
        p.reason = payload.string("reason", "");
        p.expiresAt = payload.string("expiresAt", null);
        long seconds = payload.longValue("durationSeconds", 0L);
        p.durationSeconds = seconds > 0L ? Long.valueOf(seconds) : null;
        p.issuedAt = issuedAtOf(payload);
        p.issuedByName = payload.string("issuedByName", null);
        p.issuedByUuid = payload.string("issuedByUuid", null);
        p.country = payload.string("country", null);
        p.cidr = payload.string("cidr", null);
        p.silent = payload.bool("silent", false);
        p.hidden = payload.bool("hidden", false);
        if (p.type.isEmpty()) return null;
        return p;
    }

    static String issuedAtOf(Payload payload) {
        String raw = payload.string("issuedAt", "");
        if (raw.isEmpty()) return null;
        if (raw.indexOf('-') >= 0 || raw.indexOf('T') >= 0) {
            return raw;
        }
        try {
            return Instant.ofEpochMilli(Long.parseLong(raw)).toString();
        } catch (RuntimeException e) {
            return raw;
        }
    }

    /**
     * The screen a player is shown for one punishment.
     *
     * <p>Four decisions, in this order.
     *
     * <p><strong>Which template.</strong> By family - a country ban and a subnet ban are shown
     * the ban screen, because from the player's side that is what happened - and then by whether
     * it ends. An empty permanent variant means the temporary template is used for both, which
     * is the default and is correct rather than lazy: the optional-segment rule already drops
     * the Length row when there is no length.
     *
     * <p><strong>The base.</strong> Rendered first, with the same tokens, and inserted into
     * {@code {base}} as already-parsed MiniMessage. It is rendered with a value set that has no
     * {@code base} in it, so a base that refers to itself resolves to nothing rather than
     * needing a recursion limit somebody has to defend.
     *
     * <p><strong>The tokens.</strong> {@link PunishmentView} owns them, so the disconnect screen
     * and the chat announcement cannot disagree about what "Permanent ban" or "3d 4h" means.
     *
     * <p><strong>Parsing.</strong> Once, at the end, over the finished string. Values were
     * escaped on their way in, so a reason cannot restyle the screen it appears on.
     */
    static Component render(ActivePunishment p, PunishmentSettings settings) {
        long now = System.currentTimeMillis();
        PunishmentView view = viewOf(p, settings);
        // One token set, built once. It used to be built twice per render, and each build runs
        // the sanitiser over every player-supplied value - a regex loop with up to eight passes,
        // on the login thread. The base is filled before {base} is added, so it still renders
        // with no base of its own and a self-referential base still resolves to nothing.
        Template.Values values = view.tokens(now);
        String base = Template.fill(settings.screenBase, values);
        values.putRaw("base", base);
        return Template.render(settings.screenFor(familyOf(p.type), view.permanent()), values);
    }

    /** The mirror row, as the shared renderer reads a punishment. */
    private static PunishmentView viewOf(ActivePunishment p, PunishmentSettings settings) {
        return PunishmentView.builder()
                .type(p.type)
                .targetName(p.targetName)
                .staffName(p.issuedByName)
                .id(p.id)
                .reason(p.reason)
                .serverName(settings == null ? "" : settings.serverName)
                .appealUrl(settings == null ? "" : settings.appealUrl)
                .issuedAtMillis(p.issuedAtMillis())
                .expiresAtMillis(p.expiresAtMillis())
                .lengthSeconds(p.durationSeconds)
                // p.silent || p.hidden rather than p.silent: a bot row could carry hidden without
                // silent (an older issue path, a hand-edited document, a future bot that stops
                // coercing one from the other), and the broadcast is the one place where reading
                // that row too generously cannot be taken back. Same reasoning as visibleRows
                // filtering what the bot already should not have sent.
                .silent(p.silent || p.hidden || "freeze".equals(p.type))
                .hidden(p.hidden)
                .build();
    }

    /**
     * A lifted punishment, as the revoke announcement reads it.
     *
     * <p>Three fields come from the lifting rather than from the row: the staff name is whoever
     * revoked it, the reason is the reason they gave for revoking it, and the silence is the
     * decision made about <em>this</em> announcement - which defaults to the silence of the row
     * being lifted, because announcing "Adam unbanned Steve" on a server that was never told
     * Steve was banned discloses the very thing the silent ban was hiding.
     *
     * <p><strong>The rest comes off the lifted row, including when it ended.</strong> The dates
     * used to be left unset, which made {@link PunishmentView#permanent()} true of everything and
     * {@code type} read "Permanent ban" on every revoke line - so a guild whose template used it
     * was told a tempban that had run for an hour had been a permanent one. A row that is being
     * lifted is a row this server holds, so its expiry is in hand and there is no reason to guess
     * at it. With no row at all there is nothing to read, and {@code type} resolves to empty:
     * a segment that drops beats a sentence that is wrong.
     */
    private static PunishmentView revokeView(ActivePunishment lifted, String name, String staff,
            String reason, boolean silent, boolean hidden, PunishmentSettings settings) {
        return PunishmentView.builder()
                .type(lifted == null ? "" : lifted.type)
                .targetName(name)
                .staffName(staff)
                .id(lifted == null ? "" : lifted.id)
                .reason(reason)
                .serverName(settings == null ? "" : settings.serverName)
                .appealUrl(settings == null ? "" : settings.appealUrl)
                .issuedAtMillis(lifted == null ? 0L : lifted.issuedAtMillis())
                .expiresAtMillis(lifted == null ? null : lifted.expiresAtMillis())
                .lengthSeconds(lifted == null ? null : lifted.durationSeconds)
                // A freeze is staff business in both directions: being let go announces nothing to
                // a server that was never told the player was held.
                .silent(silent || hidden || (lifted != null && "freeze".equals(lifted.type)))
                .hidden(hidden)
                .build();
    }

    /**
     * Which of the four screens a punishment type is shown on.
     *
     * <p>{@code geo} and {@code subnet} are bans as far as the player is concerned: they were
     * refused at login for where they connected from, and there is no separate screen for either
     * because writing two more templates to say "you are banned" differently helps nobody.
     */
    private static String familyOf(String type) {
        if ("mute".equals(type)) return "mute";
        if ("kick".equals(type)) return "kick";
        if ("warn".equals(type)) return "warn";
        if ("freeze".equals(type)) return "freeze";
        return "ban";
    }

    private static String formatLocal(ActivePunishment p) {
        String who = p.targetName == null ? "?" : p.targetName;
        String by = p.issuedByName == null || p.issuedByName.isEmpty() ? "" : " §7by §f" + p.issuedByName;
        String reason = p.reason == null || p.reason.isEmpty() ? "" : " §8" + p.reason;
        // Only a holder of the node is ever handed a hidden row, so the marker needs no gate of its
        // own: it is here so a holder can tell which rows in front of them nobody else sees.
        String badge = p.hidden ? " §5(hidden)" : "";
        return "§7 - §c" + p.type + " §f" + who + by + reason + badge;
    }

    private static String formatRow(Payload row) {
        String type = row.string("type", "?");
        String who = row.string("targetName", "?");
        String by = row.string("issuedByName", "");
        String reason = row.string("reason", "");
        boolean active = row.bool("active", false);
        String line = "§7 - §c" + type + " §f" + who;
        if (!by.isEmpty()) line += " §7by §f" + by;
        if (!reason.isEmpty()) line += " §8" + reason;
        if (!active) line += " §8(revoked)";
        if (row.bool("hidden", false)) line += " §5(hidden)";
        return line;
    }

    private static String joinLines(List<String> lines) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) b.append('\n');
            b.append(lines.get(i));
        }
        return b.toString();
    }

    private static String joinNames(List<String> names) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) b.append("§7, §f");
            b.append(names.get(i));
        }
        return b.toString();
    }

    private static String join(List<String> parts, int from) {
        StringBuilder b = new StringBuilder();
        for (int i = from; i < parts.size(); i++) {
            if (b.length() > 0) b.append(' ');
            b.append(parts.get(i));
        }
        return b.toString();
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException e) {
            return new UUID(0, 0);
        }
    }

    public boolean isReplaceMode() {
        ModuleContext ctx = this.context;
        return ctx != null && PunishmentSettings.from(ctx.config()).replaceMode();
    }

    public HeimdallLogger logger() {
        return context == null ? null : context.logger();
    }

    public HeimdallApi api() {
        return context == null ? null : context.api();
    }

    /** Replaces the clock the mirror and the sync read. Call before the module is enabled. */
    void clockForTest(LongSupplier value) {
        this.clock = value == null ? SYSTEM_CLOCK : value;
    }

    MirrorStore<ActivePunishment> mirrorForTest() {
        return mirror;
    }

    PunishmentOutbox outboxForTest() {
        return outbox;
    }

    FrozenPlayers frozenForTest() {
        return frozen;
    }

    LastIpStore lastIpsForTest() {
        return lastIps;
    }
}
