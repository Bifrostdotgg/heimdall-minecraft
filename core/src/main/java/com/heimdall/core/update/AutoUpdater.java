package com.heimdall.core.update;

import com.heimdall.core.http.model.PluginRelease;
import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.util.Registration;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Installs a newer stable release by itself, for a server whose admin opted in (departure D94).
 *
 * <p>Sits on top of {@link UpdateService} and adds three things it does not have: rules about
 * <em>which</em> releases may go in without a person, a decision about <em>when</em> a live swap
 * runs, and a memory, on disk, of how the last live swap went.
 *
 * <h2>The rules</h2>
 *
 * <p>Checked against the release the periodic check published, in {@link #refusal}. A release is
 * installed automatically only when every one holds: it is not a pre-release (decided from the
 * version string, so it holds while the bot serves release candidates), it was published with a
 * SHA-256, it has not failed to start here before, Bifrost has not paused automatic updates or
 * blocked this version, and it was published at least {@link #SOAK_MS} ago unless Bifrost marked it
 * urgent. {@code /hd update} by hand applies none of these.
 *
 * <h2>When the swap runs</h2>
 *
 * <p>{@link AutoUpdateMode#RESTART} never swaps. {@link AutoUpdateMode#LIVE} swaps as soon as the
 * release is installed. {@link AutoUpdateMode#EMPTY} holds the swap until nobody is online, checked
 * every {@link #IDLE_CHECK_MS}; a server that never empties gets the release at its next restart,
 * because it was installed for that restart first. Every mode installs for the restart before it
 * swaps, so the running core and the jar on disk agree whichever happens first.
 *
 * <h2>Knowing whether a swap worked</h2>
 *
 * <p>The core that asks for a swap does not survive it. So before asking, it writes the attempt to
 * {@link AutoUpdateState}, and the next core to start answers it in {@link #reconcileAtStart()}:
 * running the attempted version (or newer) means it worked; running anything older means the swap
 * rolled back. A rolled-back version is remembered as failed and never tried automatically again,
 * and its restart install is undone where the platform can, so the next restart does not load a
 * core that already failed once.
 *
 * <h2>Threading</h2>
 *
 * <p>{@link #afterCheck()} runs on the scheduler after each periodic check and hands the download
 * to {@code io}; one install runs at a time. {@link #idleTick()} runs on the scheduler and only reads
 * memory and the online list before deciding. Nothing here blocks a server thread or throws.
 */
public final class AutoUpdater {

    /** How long a release must have been published before it is installed automatically. */
    public static final long SOAK_MS = TimeUnit.HOURS.toMillis(24);

    /** How often an empty-server swap is reconsidered. */
    public static final long IDLE_CHECK_MS = TimeUnit.MINUTES.toMillis(1);

    /** How often a joining admin is reminded that automatic updates exist, at most. */
    public static final long REMINDER_INTERVAL_MS = TimeUnit.DAYS.toMillis(7);

    /** How many refused swap requests before a staged swap is left to the restart. */
    static final int MAX_SWAP_REFUSALS = 5;

    /**
     * How long after the shell accepted a swap this core may still be running before the swap is
     * taken as lost. An accepted swap replaces this core within seconds; one still running after
     * this long was refused by the shell after it was accepted (the new core would not load).
     */
    static final long SWAP_LOST_MS = TimeUnit.MINUTES.toMillis(3);

    /** Where a line for admins goes: online admins and the console. */
    public interface Admins {

        /** Tells every online admin and the console. Never throws. */
        void tell(String line);
    }

    private final HeimdallLogger logger;
    private final UpdateService service;
    private final AutoUpdateState state;
    private final Supplier<AutoUpdateMode> mode;
    private final Supplier<FleetControls> controls;
    private final BooleanSupplier nobodyOnline;
    private final LongSupplier clock;
    /** Monotonic nanoseconds, for intervals a wall-clock step must not stretch or cut short. */
    private final LongSupplier ticker;
    private final Executor io;
    private final Admins admins;
    private final Supplier<String> commandLabel;

    private final AtomicBoolean installing = new AtomicBoolean();
    private final Object pendingLock = new Object();
    private Pending pending;

    /** The swap the shell accepted and has not yet carried out, and when. Under pendingLock. */
    private Pending requested;
    private long requestedAtNanos;

    /** An attempt this core is the result of, cleared once it has fully started. */
    private volatile AutoUpdateState.Attempt startedAs;

    /** A version downloaded where the restart will not load it, waiting for an operator. */
    private volatile String manualVersion = "";

    /** A blocked restart install already reported, so it is reported once. */
    private volatile String reportedBlocked = "";

    /** The {@link InstallOutcome#stamp()} of this updater's last restart install, or 0. */
    private volatile long autoInstall;

    /** A lost swap whose restart install could not be undone yet because an install was running. */
    private final AtomicReference<Pending> revertLater = new AtomicReference<Pending>();

    /**
     * A held swap set aside because the mode stopped swapping live, offered again if the mode goes
     * back to swapping live while its install is still the current one. Under pendingLock.
     */
    private Pending parked;

    /** The version {@link #refusal} last explained, so the reason is logged once, not per tick. */
    private volatile String lastRefused = "";

    /** A line every joining admin sees until something replaces it: a failed swap, say. */
    private volatile String standingNotice = "";

    private AutoUpdater(Builder builder) {
        if (builder.logger == null || builder.service == null || builder.state == null
                || builder.io == null || builder.admins == null) {
            throw new IllegalArgumentException("logger, service, state, io and admins are required");
        }
        this.logger = builder.logger;
        this.service = builder.service;
        this.state = builder.state;
        this.mode = builder.mode == null ? constant(AutoUpdateMode.UNSET) : builder.mode;
        this.controls = builder.controls == null ? constant(FleetControls.NONE) : builder.controls;
        this.nobodyOnline = builder.nobodyOnline == null ? () -> false : builder.nobodyOnline;
        this.clock = builder.clock == null ? System::currentTimeMillis : builder.clock;
        this.ticker = builder.ticker == null ? System::nanoTime : builder.ticker;
        this.io = builder.io;
        this.admins = builder.admins;
        this.commandLabel = builder.commandLabel == null ? constant("hd") : builder.commandLabel;
    }

    public static Builder builder() {
        return new Builder();
    }

    // ── At start ─────────────────────────────────────────────────────────────

    /**
     * Answers a live swap an earlier core asked for. Call once, as this core starts, before the
     * first check. Blocking (a file read, and a jar copy on a rollback); never throws.
     */
    public void reconcileAtStart() {
        try {
            AutoUpdateState.Attempt attempt = state.attempt();
            if (attempt == null) {
                return;
            }
            String running = service.currentVersion();
            if (Versions.compare(running, attempt.version()) >= 0) {
                // Not cleared yet: this core is still starting, and if anything after this point
                // throws, the shell rolls back to the old core, which must find the attempt to
                // record the failure. confirmStarted() clears it.
                startedAs = attempt;
                return;
            }
            state.markFailed(attempt.version());
            boolean reverted = !attempt.target().isEmpty()
                    && service.revertInstall(Paths.get(attempt.target()));
            String line = "The automatic update to Heimdall " + attempt.version()
                    + " failed to start and was rolled back to " + running + ". "
                    + (reverted
                            ? "Its restart install was undone too, so a restart keeps " + running + ". "
                            : "Check plugins/ before restarting: the " + attempt.version()
                                    + " jar may still be there and would load on the next restart. ")
                    + "It will not be installed automatically again; the console has the error.";
            standingNotice = line;
            admins.tell(line);
        } catch (RuntimeException broken) {
            logger.error("could not read back the last automatic update", broken);
        }
    }

    /**
     * The core in the installed jar could not start, and the shell started this older one in its
     * place. Remembers the version so it is not installed automatically again, and tells admins,
     * including each one who joins. The installed jar is left as it is: an operator may have put it
     * there, and the next restart tries it again. Call after {@link #reconcileAtStart()}. Never
     * throws.
     *
     * @param version the version that failed; blank when the installed core is the one running
     */
    public void installedCoreFailed(String version) {
        if (version == null || version.trim().isEmpty()) {
            return;
        }
        try {
            String failed = Versions.normalize(version);
            state.markFailed(failed);
            String running = service.currentVersion();
            String line = "Heimdall " + failed + " is installed but failed to start, so the previous "
                    + "core " + running + " is running instead. Every restart tries " + failed
                    + " again until another version is installed: use /" + commandLabel.get()
                    + " update once a newer release is out, or put the " + running + " jar back in "
                    + "plugins/. The console has the error.";
            standingNotice = line;
            admins.tell(line);
        } catch (RuntimeException broken) {
            logger.error("could not record the core that failed to start", broken);
        }
    }

    /**
     * Called once this generation has finished starting. Only then is a live swap to it a
     * success: until here a late failure in the core's start rolls the shell back to the old core.
     * Never throws.
     */
    public void confirmStarted() {
        AutoUpdateState.Attempt attempt = startedAs;
        if (attempt == null) {
            return;
        }
        startedAs = null;
        try {
            state.clearAttempt(attempt.version());
            logger.info("Heimdall updated itself to " + service.currentVersion()
                    + " automatically (from " + attempt.from() + ").");
        } catch (RuntimeException broken) {
            logger.error("could not clear the automatic update record", broken);
        }
    }

    /** The boot console line for a server that has not chosen a mode, or nothing. */
    public void remindAtStart() {
        String line = reminder();
        if (line != null) {
            logger.info(line);
        }
    }

    // ── The periodic hook ────────────────────────────────────────────────────

    /**
     * Runs after every periodic check: installs what the check found, if the rules allow, and
     * reconsiders a held swap. Never blocks for the download (that goes to {@code io}); never
     * throws.
     */
    public void afterCheck() {
        try {
            // First and on its own: a withdrawn version this updater installed for the restart
            // is undone whatever the latest release is now (a hotfix still in its soak, or the
            // withdrawn release pulled from the API altogether).
            // Only while the restart install is still the one this updater made: an admin's own
            // /hd update since then (even of the same version) is theirs, and D94's fleet
            // switches never apply to it.
            retryLostSwapRevert();
            String installed = service.installedForRestart();
            long ownInstall = autoInstall;
            if (!installed.isEmpty() && ownInstall > 0 && service.installCount() == ownInstall
                    && fleet().blocked(installed) && !holding() && !installing.get()) {
                withdrawRestartInstall(installed, ownInstall);
            }
            AutoUpdateMode current = mode.get();
            if (!current.installs()) {
                return;
            }
            PluginRelease release = service.latestRelease();
            if (release == null || !service.isUpdateAvailable()) {
                return;
            }
            final String version = Versions.normalize(release.version());
            if (version.equals(service.installedForRestart())) {
                idleTick();
                return;
            }
            if (holding() || startedAs != null) {
                // A swap is held or in flight, or this core is still starting from one: a second
                // install now would replace the jar (and the proxies' backup) under it.
                return;
            }
            String refused = refusal(release);
            if (refused != null) {
                if (!version.equals(lastRefused)) {
                    lastRefused = version;
                    logger.info("Heimdall " + version + " is not being installed automatically: "
                            + refused + ". /" + commandLabel.get() + " update installs it by hand.");
                }
                return;
            }
            final PluginRelease vetted = release;
            if (service.installing()) {
                // An admin's /hd update is running; this check comes round again.
                return;
            }
            if (!installing.compareAndSet(false, true)) {
                return;
            }
            try {
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            install(vetted);
                        } finally {
                            installing.set(false);
                        }
                    }
                });
            } catch (RejectedExecutionException shuttingDown) {
                installing.set(false);
            }
        } catch (RuntimeException broken) {
            logger.error("the automatic update step failed", broken);
        }
    }

    /**
     * Why {@code release} may not be installed automatically, or {@code null} when it may.
     * Package-private for tests.
     */
    String refusal(PluginRelease release) {
        String version = Versions.normalize(release.version());
        if (Versions.isPreRelease(version)) {
            return "it is a pre-release";
        }
        if (release.sha256() == null || release.sha256().trim().isEmpty()) {
            return "it was published without a checksum, so it cannot be verified";
        }
        if (state.hasFailed(version)) {
            return "it failed to start on this server before";
        }
        if (version.equals(manualVersion)) {
            return "it is downloaded and waits to be moved into plugins/ by hand (see the console)";
        }
        FleetControls fleet = fleet();
        if (fleet.paused()) {
            return "Heimdall has paused automatic updates for now";
        }
        if (fleet.blocked(version)) {
            return "Heimdall has withdrawn this version from automatic updates";
        }
        if (!fleet.urgent(version)) {
            Long published = publishedAtMs(release.publishedAt());
            if (published == null) {
                return "its publish time is unknown, so its 24 hour wait cannot be counted";
            }
            if (clock.getAsLong() - published < SOAK_MS) {
                return "it was published less than 24 hours ago, and automatic updates wait a day";
            }
        }
        return null;
    }

    private void install(PluginRelease release) {
        String version = Versions.normalize(release.version());
        AutoUpdateMode current = mode.get();
        if (!current.installs()) {
            return;
        }
        InstallOutcome outcome = service.install(release);
        if (!outcome.installed() && UpdateService.BUSY_MESSAGE.equals(outcome.message())) {
            // Lost the race with an admin's /hd update; nothing failed, the next check retries.
            return;
        }
        if (!outcome.installed()) {
            logger.warn("the automatic update to " + version + " failed: " + outcome.message());
            if (!version.equals(lastRefused)) {
                lastRefused = version;
                admins.tell("The automatic update to Heimdall " + version + " failed: "
                        + outcome.message());
            }
            return;
        }
        standingNotice = "";
        if (outcome.needsManualStep()) {
            // The Windows proxy fallback: the running jar could not be replaced, so neither the
            // restart nor a live swap would stick. Say what the installer said, once.
            manualVersion = version;
            admins.tell("Heimdall " + version + " was downloaded automatically but needs a hand: "
                    + outcome.message());
            return;
        }
        autoInstall = outcome.stamp();
        HotSwap.Staged staged = outcome.pendingSwap();
        // Read again: the mode may have changed during the download.
        boolean wasLive = current.swapsLive();
        current = mode.get();
        if (current.swapsLive() && staged != null) {
            synchronized (pendingLock) {
                pending = new Pending(version, outcome.target(), staged, outcome.stamp());
            }
            if (!idleTick()) {
                admins.tell("Heimdall " + version + " was installed automatically. It loads on the "
                        + "next restart, or is swapped in live the next time nobody is online.");
            }
            return;
        }
        if (wasLive && !current.swapsLive() && staged != null) {
            // The mode stopped swapping live during the download: set it aside, as a held swap is,
            // so switching back still swaps it in.
            synchronized (pendingLock) {
                parked = new Pending(version, outcome.target(), staged, outcome.stamp());
            }
        }
        String live = current.swapsLive()
                ? " It cannot be swapped in live, so it waits for the restart." : "";
        admins.tell("Heimdall " + version + " was installed automatically and loads on the next "
                + "restart." + live);
    }

    // ── The held swap ────────────────────────────────────────────────────────

    /**
     * Starts the held swap if its mode and the server allow it now. Runs every
     * {@link #IDLE_CHECK_MS} and after an install. Never throws.
     *
     * @return whether a swap was requested and accepted
     */
    public boolean idleTick() {
        Pending held;
        Pending asked;
        synchronized (pendingLock) {
            held = pending;
            asked = requested;
            if (asked != null && ticker.getAsLong() - requestedAtNanos
                    < TimeUnit.MILLISECONDS.toNanos(SWAP_LOST_MS)) {
                return false;
            }
            if (asked != null) {
                requested = null;
            }
        }
        if (asked != null) {
            try {
                lostSwap(asked);
            } catch (RuntimeException broken) {
                logger.error("could not record the lost automatic swap", broken);
            }
            return false;
        }
        try {
            // Every minute, not only after the 12 hour check: a restart in between would load the
            // core that would not start.
            retryLostSwapRevert();
        } catch (RuntimeException broken) {
            logger.error("could not undo the lost automatic swap's install", broken);
        }
        if (held == null) {
            held = unpark();
        }
        if (held == null) {
            return false;
        }
        try {
            AutoUpdateMode current = mode.get();
            if (!current.swapsLive()) {
                // The mode no longer swaps live: give the install back to the restart path, where
                // a later block still withdraws it and a newer release can still be installed.
                drop(held);
                synchronized (pendingLock) {
                    parked = held;
                }
                logger.info("Heimdall " + held.version + " is no longer swapped in live (the "
                        + "automatic update mode changed); it loads on the next restart");
                return false;
            }
            if (service.installCount() != held.stamp) {
                // An admin installed by hand since (/hd update): the restart install is theirs now,
                // and this held swap would load a core that no longer matches it.
                drop(held);
                logger.info("dropped the held automatic swap to " + held.version
                        + ": Heimdall was installed by hand since");
                return false;
            }
            FleetControls fleet = fleet();
            if (fleet.blocked(held.version)) {
                UpdateService.Revert undone = service.revertInstallIf(held.stamp);
                if (undone == UpdateService.Revert.BUSY) {
                    return false;
                }
                drop(held);
                if (undone == UpdateService.Revert.NOT_OURS) {
                    return false;
                }
                if (undone == UpdateService.Revert.DONE) {
                    autoInstall = 0L;
                }
                // The restart withdrawal in afterCheck would otherwise report the same thing again.
                reportedBlocked = held.version;
                admins.tell("Heimdall withdrew " + held.version + " from automatic updates before it "
                        + "was swapped in. " + (undone == UpdateService.Revert.DONE
                                ? "Its restart install was undone."
                                : "It is still installed for the next restart."));
                return false;
            }
            if (fleet.paused()) {
                return false;
            }
            if (current == AutoUpdateMode.EMPTY && !empty()) {
                return false;
            }
            if (startedAs != null) {
                // This core is itself a swap not yet confirmed; its record must stay untouched.
                return false;
            }
            if (service.installing()) {
                // An admin's /hd update is writing the jar; its stamp moves once it lands.
                return false;
            }
            synchronized (pendingLock) {
                if (pending != held) {
                    return false;
                }
                pending = null;
            }
            return swap(held);
        } catch (RuntimeException broken) {
            logger.error("the automatic live swap step failed", broken);
            return false;
        }
    }

    private boolean swap(Pending held) {
        try {
            state.beginAttempt(held.version, service.currentVersion(), held.target);
        } catch (IOException notRecorded) {
            // Without the record nobody could tell afterwards whether the swap worked, so a core
            // that failed to start would be tried again at every restart. The restart has it anyway.
            logger.warn("not swapping " + held.version + " in live: could not record the attempt ("
                    + notRecorded.getMessage() + "); it loads on the next restart");
            return false;
        }
        boolean accepted;
        try {
            accepted = held.staged.swap(null);
        } catch (RuntimeException broken) {
            accepted = false;
        }
        if (accepted) {
            synchronized (pendingLock) {
                requested = held;
                requestedAtNanos = ticker.getAsLong();
            }
            logger.info("swapping in Heimdall " + held.version + " automatically; logins pause for a "
                    + "few seconds");
            return true;
        }
        state.clearAttempt(held.version);
        held.refusals++;
        if (held.refusals < MAX_SWAP_REFUSALS) {
            synchronized (pendingLock) {
                if (pending == null) {
                    pending = held;
                }
            }
        } else {
            logger.warn("gave up swapping " + held.version + " in live after " + held.refusals
                    + " refused requests; it loads on the next restart");
        }
        return false;
    }

    /**
     * A swap the shell accepted that never replaced this core: the shell refused the new core when
     * it came to load it. Treated like a core that failed to start.
     */
    private void lostSwap(Pending asked) {
        state.clearAttempt(asked.version);
        state.markFailed(asked.version);
        UpdateService.Revert undone = service.revertInstallIf(asked.stamp);
        String running = service.currentVersion();
        String restart;
        if (undone == UpdateService.Revert.DONE) {
            autoInstall = 0L;
            restart = "Its restart install was undone too, so a restart keeps " + running + ". ";
        } else if (undone == UpdateService.Revert.NOT_OURS) {
            restart = "Heimdall was installed by hand since, and that install is left as it is. ";
        } else if (undone == UpdateService.Revert.BUSY) {
            revertLater.set(asked);
            restart = "An update is being installed right now; the " + asked.version
                    + " restart install is undone once that finishes, unless it replaces it. ";
        } else {
            restart = "Check plugins/ before restarting: the " + asked.version
                    + " jar may still be there and would load on the next restart. ";
        }
        String line = "The automatic live swap to Heimdall " + asked.version + " did not happen: the "
                + "new core would not load (the console has why). This server is still on " + running
                + ". " + restart + "It will not be installed automatically again.";
        standingNotice = line;
        admins.tell(line);
    }

    /** Puts a parked swap back on hold when the mode swaps live again, or forgets a stale one. */
    private Pending unpark() {
        if (!mode.get().swapsLive()) {
            return null;
        }
        Pending back;
        synchronized (pendingLock) {
            back = parked;
            parked = null;
            if (back == null || pending != null || requested != null) {
                return null;
            }
        }
        if (service.installCount() != back.stamp) {
            return null;
        }
        synchronized (pendingLock) {
            if (pending != null || requested != null) {
                return null;
            }
            pending = back;
        }
        return back;
    }

    /** Retries undoing a lost swap's restart install that an install in progress held up. */
    private void retryLostSwapRevert() {
        // Claimed before the revert, so a command-thread afterCheck and the minute tick cannot both
        // act on it and report twice.
        Pending lost = revertLater.getAndSet(null);
        if (lost == null) {
            return;
        }
        UpdateService.Revert undone = service.revertInstallIf(lost.stamp);
        if (undone == UpdateService.Revert.BUSY) {
            revertLater.compareAndSet(null, lost);
            return;
        }
        String line;
        if (undone == UpdateService.Revert.DONE) {
            autoInstall = 0L;
            line = "The " + lost.version + " restart install that would not load is undone now, so "
                    + "a restart keeps " + service.currentVersion() + ".";
        } else if (undone == UpdateService.Revert.FAILED) {
            line = "The " + lost.version + " restart install that would not load could not be "
                    + "undone. Check plugins/ before restarting.";
        } else {
            line = "The " + lost.version + " restart install that would not load was replaced by "
                    + "Heimdall installed by hand.";
        }
        standingNotice = line;
        admins.tell(line);
    }

    /** Undoes a restart install of a version the fleet has since withdrawn. Reports once. */
    private void withdrawRestartInstall(String version, long stamp) {
        UpdateService.Revert undone = service.revertInstallIf(stamp);
        if (undone == UpdateService.Revert.BUSY) {
            return;
        }
        if (undone == UpdateService.Revert.NOT_OURS) {
            autoInstall = 0L;
            return;
        }
        boolean reverted = undone == UpdateService.Revert.DONE;
        if (reverted) {
            autoInstall = 0L;
        }
        if (reverted || !version.equals(reportedBlocked)) {
            reportedBlocked = version;
            admins.tell("Heimdall withdrew " + version + " from automatic updates after it was "
                    + "installed here. " + (reverted
                            ? "The restart install was undone, so a restart keeps "
                                    + service.currentVersion() + "."
                            : "It could not be undone; it is still installed for the next restart."));
        }
    }

    private boolean holding() {
        synchronized (pendingLock) {
            return pending != null || requested != null;
        }
    }

    private void drop(Pending held) {
        synchronized (pendingLock) {
            if (pending == held) {
                pending = null;
            }
        }
    }

    private boolean empty() {
        try {
            return nobodyOnline.getAsBoolean();
        } catch (RuntimeException unknown) {
            // The online list could not be read. Not knowing is not "nobody": swap later.
            return false;
        }
    }

    /**
     * Starts {@link #idleTick()} every {@link #IDLE_CHECK_MS} on {@code scheduler}.
     *
     * @return the handle that stops it; {@link Registration#NONE} if the scheduler is shutting down
     */
    public Registration startIdleChecks(ScheduledExecutorService scheduler) {
        try {
            final ScheduledFuture<?> handle = scheduler.scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    try {
                        idleTick();
                    } catch (RuntimeException broken) {
                        logger.error("the automatic live swap check failed", broken);
                    }
                }
            }, IDLE_CHECK_MS, IDLE_CHECK_MS, TimeUnit.MILLISECONDS);
            return Registration.once(new Runnable() {
                @Override
                public void run() {
                    handle.cancel(false);
                }
            });
        } catch (RejectedExecutionException shuttingDown) {
            return Registration.NONE;
        }
    }

    // ── What admins are told ─────────────────────────────────────────────────

    /** The current mode. */
    public AutoUpdateMode mode() {
        return mode.get();
    }

    /**
     * The opt-in reminder, or {@code null} once a mode has been chosen (including {@code off}).
     * Appended to {@code /hd version} and {@code /hd update}, and the update join notice.
     */
    public String reminder() {
        if (mode.get() != AutoUpdateMode.UNSET) {
            return null;
        }
        String label = commandLabel.get();
        return "Turn on automatic updates with /" + label + " autoupdate empty, or run /" + label
                + " autoupdate off to stop this reminder.";
    }

    /**
     * The line for an admin joining now, or {@code null}: a standing notice (a failed swap)
     * whenever there is one, otherwise the opt-in reminder at most once every
     * {@link #REMINDER_INTERVAL_MS}. Non-blocking apart from a small file read; never throws.
     *
     * @param updateNoticeShown whether the join already carries an update notice, which then takes
     *     the reminder along regardless of the weekly pace
     */
    public String joinNotice(boolean updateNoticeShown) {
        try {
            String standing = standingNotice;
            if (!standing.isEmpty()) {
                return standing;
            }
            String line = reminder();
            if (line == null) {
                return null;
            }
            if (updateNoticeShown) {
                return line;
            }
            long now = clock.getAsLong();
            if (now - state.lastReminderMs() < REMINDER_INTERVAL_MS) {
                return null;
            }
            state.setLastReminderMs(now);
            return line;
        } catch (RuntimeException broken) {
            logger.debug(() -> "could not build the auto-update join notice: " + broken);
            return null;
        }
    }

    /** The standing notice (a failed swap), or {@code null} when there is none. */
    public String standingNotice() {
        String standing = standingNotice;
        return standing.isEmpty() ? null : standing;
    }

    /** What {@code /hd autoupdate} prints about the current state, one line each. */
    public List<String> status() {
        List<String> lines = new ArrayList<String>();
        AutoUpdateMode current = mode.get();
        lines.add("Automatic updates: " + describe(current));
        FleetControls fleet = fleet();
        if (fleet.paused()) {
            lines.add("Heimdall has paused automatic updates on every server for now.");
        }
        String installed = service.installedForRestart();
        Pending held;
        synchronized (pendingLock) {
            held = pending;
        }
        if (held != null) {
            lines.add("Heimdall " + held.version + " is installed and waiting to be swapped in live"
                    + (current == AutoUpdateMode.EMPTY ? " when nobody is online." : "."));
        } else if (!installed.isEmpty()) {
            lines.add("Heimdall " + installed + " is installed and loads on the next restart.");
        }
        PluginRelease release = service.latestRelease();
        if (current.installs() && release != null && service.isUpdateAvailable()
                && !Versions.normalize(release.version()).equals(installed)) {
            String refused = refusal(release);
            lines.add(refused == null
                    ? "Heimdall " + Versions.normalize(release.version())
                            + " will be installed at the next check."
                    : "Heimdall " + Versions.normalize(release.version())
                            + " is not being installed automatically: " + refused + ".");
        }
        if (!standingNotice.isEmpty()) {
            lines.add(standingNotice);
        }
        if (!state.failedVersions().isEmpty()) {
            lines.add("Never installed automatically here after failing: "
                    + String.join(", ", state.failedVersions()) + ".");
        }
        return Collections.unmodifiableList(lines);
    }

    /** A sentence for {@code mode}. */
    public static String describe(AutoUpdateMode mode) {
        switch (mode) {
            case OFF:
                return "off.";
            case RESTART:
                return "restart: new releases are installed for the next restart.";
            case EMPTY:
                return "empty: new releases are installed for the next restart and swapped in live "
                        + "when nobody is online.";
            case LIVE:
                return "live: new releases are installed and swapped in live straight away; logins "
                        + "pause for a few seconds.";
            case UNSET:
            default:
                return "not chosen yet, so nothing is installed automatically.";
        }
    }

    // ── Internals ────────────────────────────────────────────────────────────

    private FleetControls fleet() {
        try {
            FleetControls current = controls.get();
            return current == null ? FleetControls.NONE : current;
        } catch (RuntimeException broken) {
            return FleetControls.NONE;
        }
    }

    /** GitHub's {@code published_at}, or {@code null} when absent or unreadable. */
    static Long publishedAtMs(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        try {
            return Long.valueOf(Instant.parse(raw.trim()).toEpochMilli());
        } catch (DateTimeParseException unreadable) {
            return null;
        }
    }

    private static <T> Supplier<T> constant(final T value) {
        return new Supplier<T>() {
            @Override
            public T get() {
                return value;
            }
        };
    }

    /** An installed release whose live swap is being held. */
    private static final class Pending {

        final String version;
        final Path target;
        final HotSwap.Staged staged;
        /** The {@link InstallOutcome#stamp()} of the install this swap would load. */
        final long stamp;
        int refusals;

        Pending(String version, Path target, HotSwap.Staged staged, long stamp) {
            this.version = version;
            this.target = target;
            this.staged = staged;
            this.stamp = stamp;
        }
    }

    public static final class Builder {

        private HeimdallLogger logger;
        private UpdateService service;
        private AutoUpdateState state;
        private Supplier<AutoUpdateMode> mode;
        private Supplier<FleetControls> controls;
        private BooleanSupplier nobodyOnline;
        private LongSupplier clock;
        private LongSupplier ticker;
        private Executor io;
        private Admins admins;
        private Supplier<String> commandLabel;

        private Builder() {
        }

        public Builder logger(HeimdallLogger value) {
            this.logger = value;
            return this;
        }

        public Builder service(UpdateService value) {
            this.service = value;
            return this;
        }

        public Builder state(AutoUpdateState value) {
            this.state = value;
            return this;
        }

        public Builder mode(Supplier<AutoUpdateMode> value) {
            this.mode = value;
            return this;
        }

        public Builder controls(Supplier<FleetControls> value) {
            this.controls = value;
            return this;
        }

        public Builder nobodyOnline(BooleanSupplier value) {
            this.nobodyOnline = value;
            return this;
        }

        public Builder clock(LongSupplier value) {
            this.clock = value;
            return this;
        }

        /** Monotonic nanoseconds; {@link System#nanoTime()} unless a test sets it. */
        public Builder ticker(LongSupplier value) {
            this.ticker = value;
            return this;
        }

        public Builder io(Executor value) {
            this.io = value;
            return this;
        }

        public Builder admins(Admins value) {
            this.admins = value;
            return this;
        }

        public Builder commandLabel(Supplier<String> value) {
            this.commandLabel = value;
            return this;
        }

        public AutoUpdater build() {
            return new AutoUpdater(this);
        }
    }
}
