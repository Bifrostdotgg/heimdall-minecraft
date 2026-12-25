package com.heimdall.platform.bukkit;

import com.heimdall.core.BuildConstants;
import com.heimdall.core.admin.AdminCommand;
import com.heimdall.core.admin.AdminContext;
import com.heimdall.core.concurrent.HeimdallExecutors;
import com.heimdall.core.config.BootstrapConfig;
import com.heimdall.core.config.BootstrapStore;
import com.heimdall.core.config.ServerRole;
import com.heimdall.core.feed.Audience;
import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.log.JulLogger;
import com.heimdall.core.migrate.MigrationResult;
import com.heimdall.core.platform.InstanceRoleDetector;
import com.heimdall.core.util.Registration;
import com.heimdall.core.wiring.FeedWiring;
import com.heimdall.core.wiring.HeimdallRuntime;
import com.heimdall.core.wiring.MigrationBoot;
import com.heimdall.core.wiring.UpdateWiring;
import com.heimdall.platform.bukkit.adapter.BukkitAdapters;
import com.heimdall.platform.bukkit.adapter.TickSource;
import com.heimdall.platform.common.CoreRegistrations;
import com.heimdall.platform.common.FloodgateIdentityProvider;
import com.heimdall.platform.common.HeimdallModules;
import com.heimdall.platform.common.ShellHotSwap;
import com.heimdall.platform.common.TunnelSpiService;
import com.heimdall.shell.contract.ShellContext;
import java.io.File;
import java.util.Collections;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import org.bukkit.Bukkit;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Everything {@code onEnable} does, in a class that is not a {@code JavaPlugin}.
 *
 * <p>The split is the point of phase 1c. v2's two entry points were 1,086 and 1,311 lines and both
 * were {@code JavaPlugin}/{@code @Plugin} subclasses, which meant none of the wiring could be
 * looked at without a running server — so it was never looked at, and the two copies drifted. Here
 * the {@code JavaPlugin} is a shell that owns the Bukkit lifecycle and nothing else, this class
 * owns the order things are built in, and {@link HeimdallRuntime} owns everything that is not
 * Bukkit-specific at all.
 *
 * <h2>Order, and why it is this one</h2>
 *
 * <ol>
 *   <li><strong>Bootstrap first, for the role only.</strong> An explicitly configured role beats
 *       detection, and the resolved role has to be settled before the platform facade exists —
 *       module eligibility is decided against it.
 *   <li><strong>Executors, then the platform, then the runtime.</strong> The two genuinely need
 *       each other: the console tap and the LuckPerms bridge run work on {@code heimdall-io}, and
 *       the runtime cannot be built without a platform. Creating the pools here and handing
 *       ownership to the runtime is what breaks the cycle without a setter that would let either
 *       object be observed half-built.
 *   <li><strong>Listeners, command, SPI.</strong>
 *   <li><strong>{@code runtime.start()} last</strong>, so nothing can receive an event before the
 *       thing that handles it exists.
 * </ol>
 *
 * <h2>Every registration is undone here, not by the server</h2>
 *
 * <p>Since the hot-swap split (departure D87) this class runs in a core generation that can be
 * stopped while the server, and the shell's plugin, keep running. Bukkit only cleans up after a
 * plugin it disables, and a swap disables nothing, so every listener, task and command this class
 * registers goes through {@link CoreRegistrations} and is undone in {@link #disable()}, newest
 * first. Nothing here may call {@code HandlerList.unregisterAll(plugin)},
 * {@code cancelTasks(plugin)} or {@code ServicesManager.unregisterAll(plugin)}: the plugin is the
 * shell's, and those calls would take the shell's own login gate, relays and tunnel with them.
 *
 * <p>Teardown is the reverse of whatever actually got built, and every step is contained. Not "the
 * exact reverse": {@code onEnable} catches everything, so a throw half-way through this leaves a
 * server running with some of it constructed, and {@link #disable()} is the only thing that will
 * ever be called again. It null-guards each step independently rather than assuming the one before
 * it ran.
 */
final class BukkitBootstrap {

    private final JavaPlugin plugin;
    private final HeimdallLogger logger;

    /** The shell this generation runs under. */
    private final ShellContext shell;

    /** This generation's listeners, timers and bindings, undone newest first on disable. */
    private final CoreRegistrations registrations;
    private final long startedAtMs = System.currentTimeMillis();

    /**
     * This plugin's own jar, from {@code JavaPlugin.getFile()}.
     *
     * <p>Passed in rather than read here because {@code getFile()} is {@code protected} and only the
     * {@code JavaPlugin} subclass can call it. The self-updater needs it: Bukkit applies a staged
     * update by matching <em>file names</em>, so writing the download under the release's own name
     * rather than this one would leave two Heimdall jars in {@code plugins/} after the restart.
     * {@code null} on a loader that does not expose it, in which case the updater refuses rather
     * than guessing.
     */
    private final File ownJar;

    /**
     * Held rather than kept in a local, because a throw part-way through {@link #enable()} would
     * otherwise strand three thread pools with nothing holding a reference to them.
     *
     * <p>Ownership passes to the runtime once it is built, so {@link #disable()} closes these
     * directly only in the window where the runtime does not exist yet.
     */
    private HeimdallExecutors executors;

    private BukkitPlatform platform;
    private HeimdallRuntime runtime;

    /** The tunnel backend handed to the shell's permanent {@code HeimdallTunnel}. */
    private Registration spi = Registration.NONE;

    /** This generation's backend for the shell's public {@code HeimdallPunishments}. */
    private Registration punishmentSpi = Registration.NONE;

    /** The {@code /hd} and {@code /hwl} registrations, unbound on disable. */
    private Registration adminCommands = Registration.NONE;

    /** Held so disable can release the main thread's chat relay state; see its close(). */
    private BukkitChatListener chatListener;

    /** The updater's periodic check, its {@code update} subscription and its join notice. */
    private Registration updates = Registration.NONE;

    BukkitBootstrap(JavaPlugin plugin, File ownJar, ShellContext shell) {
        this.plugin = plugin;
        this.ownJar = ownJar;
        this.shell = shell;
        this.registrations = new CoreRegistrations(shell);
        this.logger = new JulLogger(plugin.getLogger());
    }

    /**
     * Builds and starts everything.
     *
     * <p>Every expected reason this could fail (no config, no LuckPerms, an unattachable logging
     * backend) is a reason to run in a reduced state and say so, and none of them throws. What does
     * throw is a genuine bug, and since departure D87 it reaches the shell through
     * {@link BukkitCore#start}, which unwinds the half-built generation and reports it.
     */
    void enable() {
        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.isDirectory() && !dataFolder.mkdirs()) {
            // Bukkit only creates a plugin's directory if it ships a config.yml, and this one
            // deliberately does not — every setting is either bootstrap.yml or the dashboard's.
            logger.warn("could not create " + dataFolder + " — configuration will not persist");
        }

        BootstrapStore store =
                new BootstrapStore(logger, dataFolder.toPath().resolve("bootstrap.yml"));
        // Before the bootstrap is read, because on the first boot after a v2 upgrade this is what
        // writes it. A server that already has one short-circuits immediately, so this costs a
        // couple of stat calls on every other boot. v2's directory is the sibling
        // plugins/HeimdallWhitelist/, which is where every real upgrade's config actually is.
        MigrationResult migration = MigrationBoot.migrate(
                logger, store, dataFolder.toPath(), MigrationBoot.V2_BUKKIT_DIRECTORY);

        // Read once and passed to both consumers. Two reads would be two chances to disagree about
        // what is on disk if a setup command wrote between them, and it is a file parse on the
        // boot path either way.
        BootstrapConfig bootstrap = store.load();
        BukkitRoleDetector detector = new BukkitRoleDetector(Bukkit.getWorldContainer(), logger);
        // learnedRole is what the bot taught this server about its proxy on an earlier boot; see
        // ProxyRoleLearner. The same detector goes to the runtime so it can keep that up to date.
        ServerRole role = InstanceRoleDetector.resolve(
                bootstrap.role(), bootstrap.learnedRole(), detector, logger);

        executors = new HeimdallExecutors(logger);
        platform = new BukkitPlatform(
                plugin, logger, role, detector.isBehindProxy(), executors, registrations);

        TickSource ticks = BukkitAdapters.tickSource(logger);
        runtime = HeimdallRuntime.builder(logger, platform)
                .executors(executors)
                .bootstrapStore(store)
                .roleDetector(detector)
                .identitySource(new BukkitIdentitySource(role, startedAtMs))
                .commandLabel("hd")
                .healthSource(new BukkitHealthSource(ticks))
                .bedrockIdentityProvider(FloodgateIdentityProvider.create())
                .handoff(shell.handoff())
                .build();

        // Between build() and start(), which is the gap the runtime leaves open for exactly this:
        // modules must be registered before the first reconcile, and start() is what runs it.
        AdminContext.Builder admin = AdminContext.builder(runtime)
                .role(role)
                .pluginVersion(BuildConstants.VERSION)
                .core(shell.core().toString(), shell.shellVersion());
        punishmentSpi = HeimdallModules.registerAll(runtime, admin, shell);

        BukkitUpdateInstaller installer = new BukkitUpdateInstaller(logger, ownJar, dataFolder);
        FeedWiring.Installed feed = FeedWiring.install(
                logger, BuildConstants.VERSION, runtime, Audience.BUKKIT);
        UpdateWiring.Installed update = UpdateWiring.install(
                logger, BuildConstants.VERSION, runtime, installer.isUsable() ? installer : null,
                new ShellHotSwap(shell), feed.controls());
        final Registration updateChecks = update.periodicChecks();
        final Registration feedPoll = feed.handle();
        updates = Registration.once(() -> {
            feedPoll.close();
            updateChecks.close();
        });
        admin.updates(update.admin()).news(feed.service());

        registerListeners();
        registerCommands(admin.build());
        registerSpi();

        boolean tapped = platform.attachConsoleTap();
        runtime.start();

        // After start(), because it schedules against the runtime's pools and waits for the guild
        // that start() is what begins resolving. A no-op unless this boot migrated something.
        MigrationBoot.scheduleImport(logger, runtime, migration);

        logger.info("Heimdall v" + BuildConstants.VERSION + " enabled — role " + role.wireName()
                + ", ticks via " + ticks.describe() + ", scheduler " + platform.schedulerKind()
                + ", console tap " + (tapped ? "on" : "off"));

        // Last: only a generation that got this far has really started, so only now may an
        // automatic live swap to this version be counted as a success (departure D94).
        update.confirmStarted();
    }

    /**
     * Shuts everything down in reverse. Contained step by step; the pools stop last.
     *
     * <p><strong>It also has to unwind a half-built enable.</strong> {@code onEnable} catches
     * everything, so a throw part-way through {@link #enable()} leaves the server running with
     * whatever had been constructed by then — pools, an attached appender — and this is the only
     * thing that will ever be called again. So every step is null-guarded independently rather than
     * assuming the previous one ran, and the executors are closed directly when the runtime that
     * would otherwise own them was never built.
     */
    void disable() {
        guarded("stopping the update checker", new Runnable() {
            @Override
            public void run() {
                updates.close();
            }
        });
        updates = Registration.NONE;

        guarded("releasing chat relay state", new Runnable() {
            @Override
            public void run() {
                final BukkitChatListener chat = chatListener;
                if (chat != null && platform != null) {
                    // The state lives in a ThreadLocal on the main thread. A swap stops this core on
                    // the shell's swap thread, where remove() would clear nothing, so it hops; at
                    // server stop this already is the main thread and it runs inline.
                    platform.mainThread().execute(new Runnable() {
                        @Override
                        public void run() {
                            chat.close();
                        }
                    });
                }
            }
        });
        chatListener = null;

        guarded("unregistering the admin command", new Runnable() {
            @Override
            public void run() {
                adminCommands.close();
            }
        });
        adminCommands = Registration.NONE;

        guarded("unbinding the tunnel SPI", new Runnable() {
            @Override
            public void run() {
                spi.close();
            }
        });
        spi = Registration.NONE;

        guarded("unbinding the punishments SPI", new Runnable() {
            @Override
            public void run() {
                punishmentSpi.close();
            }
        });
        punishmentSpi = Registration.NONE;

        guarded("unregistering listeners and timers", new Runnable() {
            @Override
            public void run() {
                // Before the runtime stops, so no event or timer reaches a runtime that is going
                // away. Never unregisterAll(plugin): the plugin is the shell's (see the class note).
                registrations.closeAll(logger);
            }
        });

        guarded("handing state to the next core", new Runnable() {
            @Override
            public void run() {
                if (runtime != null && shell.isSwapping()) {
                    shell.handOff(runtime.exportHandoff());
                }
            }
        });

        guarded("stopping the runtime", new Runnable() {
            @Override
            public void run() {
                if (runtime != null) {
                    // Closes the executors too — ownership transferred when they were handed to the
                    // builder.
                    runtime.close();
                } else if (executors != null) {
                    // enable() threw between constructing the pools and constructing the runtime.
                    // Nothing else holds them, and three pools of daemon threads outliving a failed
                    // enable is a leak per /reload.
                    executors.shutdown();
                }
            }
        });
        runtime = null;
        executors = null;

        guarded("closing the platform", new Runnable() {
            @Override
            public void run() {
                if (platform != null) {
                    platform.close();
                }
            }
        });
        platform = null;

        if (shell.isSwapping()) {
            logger.info("Heimdall core v" + BuildConstants.VERSION + " stopped for a swap");
        } else {
            logger.info("Heimdall v" + BuildConstants.VERSION + " shutting down");
        }
    }

    /**
     * Runs one teardown step so its failure cannot skip the steps after it.
     *
     * <p>{@code Throwable}, not {@code RuntimeException}. What actually escapes on the way out is a
     * {@code NoSuchMethodError} or {@code NoClassDefFoundError} from an API that moved between
     * server versions — the failure class departures D43, D44 and D45 are about, and the one this
     * platform's listeners already catch. Left uncontained it skips the platform close, which is
     * what detaches the root log4j appender: a module throwing an {@code Error} from
     * {@code disable()} would leak one appender per {@code /reload} and swallow the shutdown banner
     * the boot-smoke matrix asserts on.
     *
     * <p>The field is nulled by the caller after each step rather than inside it, so a step that
     * fails part-way still leaves nothing for a second {@code disable()} to trip over.
     */
    private void guarded(String what, Runnable step) {
        try {
            step.run();
        } catch (Throwable failed) {
            logger.error(what + " failed; continuing with the rest of shutdown", failed);
        }
    }

    // ── Wiring ───────────────────────────────────────────────────────────────

    /**
     * Registers {@code listener}'s annotated handlers and tracks a handle that unregisters them.
     *
     * <p>Every listener class here is package-private and final. That is load-bearing: Paper 1.16's
     * {@code EventExecutor.create} caches a generated executor class in a static map only for a
     * public listener with a public handler, and such a cache entry would pin this core's
     * classloader for the life of the server. {@code BukkitListenerShapeTest} holds the line.
     */
    private void listen(final Listener listener) {
        Bukkit.getPluginManager().registerEvents(listener, plugin);
        registrations.track(Registration.once(new Runnable() {
            @Override
            public void run() {
                HandlerList.unregisterAll(listener);
            }
        }));
    }

    private void registerListeners() {
        // The login decision, bound to the shell's permanent pre-login listener rather than
        // registered as a listener of its own: a swap must never leave a window with no login
        // listener at all, in which everybody would be admitted (departure D87).
        registrations.keep(shell.bindLoginGate(new BukkitLoginListener(
                logger, runtime.loginPipeline(), platform.integrations().floodgate())));
        // Before the chat listener, so the first line typed already knows whether ChatControl is
        // deciding channels. attach() also registers ChatControl's channel hook when it is there.
        platform.chatControl().attach(runtime.chatPipeline());
        // PremiumVanish's hide/show hook, in place before the first join on an ordinary boot
        // (plugin.yml softdepends on it). A miss is looked for again within seconds. Departures D88, D92.
        platform.vanish().prepare();
        // Paper's AsyncChatEvent, looked up by name through the server's own loader: it fires after
        // the legacy chat event, and plugins (ChatControl among them) do their work there, so on
        // Paper the relay waits for it. Absent on Spigot. See D85.
        final BukkitChatListener chat = new BukkitChatListener(
                logger, runtime.chatPipeline(), platform.messenger(), platform.chatControl(),
                BukkitChatListener.ModernChat.detect(Bukkit.class.getClassLoader()),
                new IntSupplier() {
                    @Override
                    public int getAsInt() {
                        return Bukkit.getOnlinePlayers().size();
                    }
                },
                new BooleanSupplier() {
                    @Override
                    public boolean getAsBoolean() {
                        // Null once disabled: an async chat event can outlive the listener.
                        HeimdallRuntime current = runtime;
                        return current != null && current.bootstrap().relayChatEarly();
                    }
                });
        // The Paper hook first, then the legacy handlers: a line arriving between the two (only
        // possible during a /reload or a plugin-manager load) would otherwise find the hook
        // PENDING and be dropped.
        chat.installModern(new BukkitChatListener.ModernRegistrar() {
            @Override
            public void register(Class<? extends Event> type, EventExecutor executor) {
                // ignoreCancelled false: the handler must run for a cancelled line too, to release
                // what the legacy handler parked; it checks cancellation itself.
                Bukkit.getPluginManager().registerEvent(
                        type, chat, EventPriority.MONITOR, executor, plugin, false);
            }
        });
        // listen() unregisters by listener object, which covers the modern MONITOR registration
        // above as well: it was made with the same listener.
        listen(chat);
        chatListener = chat;
        platform.chatRelayNote(chat::relayNote);
        logger.debug(() -> "chat relay: Paper chat hook " + chat.modernState());
        listen(new BukkitCommandListener(logger, runtime.commandPipeline(), platform.messenger(),
                BukkitCommandLabels.create(logger)));
        listen(new BukkitPunishmentGuard(logger));
        // Phase 1c deliberately shipped no join/quit listeners rather than dead ones; the whitelist
        // mirror's extension windows are the first real consumer and arrive in 1d. See seam S1.
        listen(new BukkitSessionListener(
                logger, runtime.playerSessions(), platform.playerDirectory()));
        // Deaths, on the Bukkit family only: neither proxy has a death event, so a backend is the
        // only place the server's own death message exists at all. Departure D80.
        listen(new BukkitDeathListener(
                logger, runtime.playerSessions(), platform.playerDirectory()));
    }

    /**
     * Binds {@code /hd} (and {@code /heimdall}), plus the deprecated {@code /hwl} alias.
     *
     * <p>Through the platform's own {@link com.heimdall.core.command.CommandRegistrar} rather than
     * by reaching for a {@code PluginCommand} directly, so the admin tree gets the same permission
     * gate, the same containment of a handler that throws and the same collision warning every
     * module command already gets — and so the proxy's copy is the identical code.
     *
     * <p>Both names must be in {@code plugin.yml}: Bukkit fixes a command's existence at load time,
     * and the registrar warns rather than throwing when one is missing (D53).
     */
    private void registerCommands(AdminContext admin) {
        adminCommands = AdminCommand.install(
                platform.commands(), admin, "hd", Collections.singletonList("heimdall"));
    }

    /**
     * Hands this generation's tunnel to the shell. The {@code HeimdallTunnel} other plugins find in
     * the {@code ServicesManager} and {@code HeimdallTunnelProvider} is the shell's, published once
     * and never replaced, so a plugin that cached it keeps working across a swap (departure D87).
     */
    private void registerSpi() {
        spi = TunnelSpiService.install(logger, runtime, shell);
    }
}
