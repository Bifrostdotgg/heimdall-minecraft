package com.heimdall.core.update;

import com.heimdall.core.http.model.PluginRelease;
import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.util.Registration;
import com.heimdall.core.util.Strings;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Knows whether this server is behind, and installs the fix when asked.
 *
 * <p>v2's {@code UpdateChecker} state machine, plus the scheduling that v2 spread across its two
 * plugin classes, minus the {@code ApiClient} and {@code File} dependencies that made it
 * untestable. Everything platform-shaped is behind {@link ReleaseSource} and
 * {@link UpdateInstaller}.
 *
 * <h2>An update check is nobody's emergency</h2>
 *
 * <p>Every public method here is documented as never throwing, and that is a design position rather
 * than defensive coding. The bot being unreachable, answering nonsense, or reporting no release at
 * all are all ordinary states — a bot redeploy makes every server in the fleet see them at once —
 * and none of them is worth a stack trace in a server log, let alone a failed boot. So a failed
 * check logs one debug line, publishes nothing, and leaves the previous answer in place. What
 * <em>is</em> worth an operator's attention is the opposite case, and that gets v2's five-line
 * warning banner.
 *
 * <h2>Published state is one object, not four fields</h2>
 *
 * <p>v2 had {@code volatile PluginReleaseInfo latestRelease} and {@code volatile boolean
 * updateAvailable} written one after the other. Two threads can reach {@link #checkNow()} at once —
 * the periodic tick and an operator running {@code /hd version} — and with separate volatiles a
 * reader between those two writes sees one check's release with the other check's verdict. The
 * window is small and the consequence is real: {@link #joinNotice} would render "3.0.0 → 3.0.0", or
 * a command would offer an update for a release that is not newer.
 *
 * <p>Here the three published facts — the release, the verdict, and whether any check has ever
 * succeeded — live on one immutable {@link Published} object in a single volatile field. Concurrent
 * checks then race to <em>replace</em> it, which is fine: both answers were true when they were
 * computed, and whichever lands last is the more recent. No reader can observe a mixture. Reads
 * that need more than one fact ({@link #joinNotice}) take one snapshot into a local and use that,
 * rather than reading the field twice. {@link #updateNow()} does not read the field at all: it acts
 * on the answer its own check returned, so a concurrent periodic tick cannot change its decision.
 *
 * <h2>Threading and ownership</h2>
 *
 * <p>{@link #checkNow()} and {@link #updateNow()} <strong>block</strong> — on the release future and
 * on a multi-megabyte download respectively — and must never be called on a server or proxy thread.
 * Their callers are the periodic task on {@code heimdall-sched} and the platform command handlers,
 * which run them on an async task.
 *
 * <p><strong>This service does not own the scheduler it is handed.</strong> {@link Registration}
 * from {@link #startPeriodicChecks} cancels the repeating task and nothing else; the caller shares
 * that scheduler with everything else Heimdall runs on a timer. It does not own the
 * {@link UpdateDownloader} or the {@link UpdateInstaller} either — both are wiring-supplied and
 * outlive it.
 */
public final class UpdateService {

    private final HeimdallLogger logger;
    private final String currentVersion;
    private final ReleaseSource releases;
    private final UpdateInstaller installer;
    private final UpdateDownloader downloader;
    private final ScheduledExecutorService scheduler;
    private final HotSwap hotSwap;

    private volatile Published published = Published.NOTHING;
    private volatile Registration periodic = Registration.NONE;
    private volatile String installedForRestart = "";
    private volatile java.nio.file.Path installedForRestartTarget;

    /**
     * Guards the restart install's record and its changes: {@link #installs},
     * {@link #installsRunning}, and every revert, so a conditional revert cannot interleave with
     * an install writing the same jar.
     */
    private final Object installLock = new Object();
    private long installs;
    private int installsRunning;

    /** What {@link #install} answers while another install runs. */
    public static final String BUSY_MESSAGE =
            "Another update is being installed right now. Try again in a minute.";

    /** What {@link #revertInstallIf} did. */
    public enum Revert {
        /** Undone: the next restart loads the version that was running before. */
        DONE,
        /** Tried and failed; the install is still in place. */
        FAILED,
        /** Not tried: the restart install has changed since that stamp (an admin's own install). */
        NOT_OURS,
        /** Not tried: an install is running right now. Ask again later. */
        BUSY
    }
    private boolean started;

    public UpdateService(
            HeimdallLogger logger,
            String currentVersion,
            ReleaseSource releases,
            UpdateInstaller installer,
            UpdateDownloader downloader,
            ScheduledExecutorService scheduler) {
        this(logger, currentVersion, releases, installer, downloader, scheduler, HotSwap.NONE);
    }

    /**
     * With a hot-swap shell behind it: an installed release whose download was verified, and whose
     * core is built for this shell, is also swapped in live (see {@link #updateNow()}).
     */
    public UpdateService(
            HeimdallLogger logger,
            String currentVersion,
            ReleaseSource releases,
            UpdateInstaller installer,
            UpdateDownloader downloader,
            ScheduledExecutorService scheduler,
            HotSwap hotSwap) {
        if (logger == null || releases == null || scheduler == null) {
            throw new IllegalArgumentException("logger, release source and scheduler are required");
        }
        this.logger = logger;
        this.currentVersion = Versions.normalize(currentVersion);
        this.releases = releases;
        this.installer = installer;
        this.downloader = downloader;
        this.scheduler = scheduler;
        this.hotSwap = hotSwap == null ? HotSwap.NONE : hotSwap;
    }

    /**
     * The downloader {@link #updateNow()} installs with, or {@code null} with no installer. Exposed
     * so a test can check which release repository it is pinned to (departure D87).
     */
    public UpdateDownloader downloader() {
        return downloader;
    }

    // ── Reads ────────────────────────────────────────────────────────────────

    /** The version this server is running, with any leading {@code v} stripped. */
    public String currentVersion() {
        return currentVersion;
    }

    /** Whether the bot has reported something newer than {@link #currentVersion()}. */
    public boolean isUpdateAvailable() {
        return published.available;
    }

    /** The latest release the bot reported, or {@code null} before a successful check. */
    public PluginRelease latestRelease() {
        return published.release;
    }

    /**
     * Whether a check has completed and published an answer.
     *
     * <p>False after a check that failed, and also after one the bot answered with no release —
     * "we asked and got nothing" is not an answer worth telling an operator they have.
     */
    public boolean hasChecked() {
        return published.checked;
    }

    // ── The check ────────────────────────────────────────────────────────────

    /**
     * Asks for the latest release and updates the published state.
     *
     * <p><strong>Blocking</strong>, bounded by {@link ReleaseSource#joinTimeoutMs()}. Never throws.
     *
     * @return whether an update is available as of this check; {@code false} on any failure
     */
    public boolean checkNow() {
        return check(false);
    }

    /**
     * {@link #checkNow()}, asking the bot to skip its release cache.
     *
     * <p>For checks an operator asked for by hand: {@code /hd check}, and {@link #updateNow()},
     * which every caller reaches from a command or a dashboard request. The periodic tick never
     * uses this - see {@link ReleaseSource#latestRelease(boolean)}.
     */
    public boolean checkNowFresh() {
        return check(true);
    }

    private boolean check(boolean fresh) {
        try {
            Published answer = fetch(fresh);
            return answer != null && answer.available;
        } catch (Exception failed) {
            // Everything, including a timeout and an interrupt. The previous answer stands: a bot
            // that is briefly down must not make a server forget an update it already knows about.
            checkFailed(failed);
            return false;
        }
    }

    /**
     * One check: asks for the latest release, publishes the answer, and returns it.
     *
     * @return this check's answer, or {@code null} when the bot reported no release
     * @throws Exception when the bot could not be asked; nothing is published then
     */
    private Published fetch(boolean fresh) throws Exception {
        PluginRelease release = releases.latestRelease(fresh)
                .get(releases.joinTimeoutMs(), TimeUnit.MILLISECONDS);
        if (release == null || Strings.isBlank(release.version())) {
            logger.debug("no release information returned by the bot");
            return null;
        }
        boolean available = Versions.isNewer(release.version(), currentVersion);
        Published answer = new Published(release, available, true);
        published = answer;
        if (available) {
            announce(release);
        } else {
            logger.info("Heimdall is up to date (" + currentVersion + ").");
        }
        return answer;
    }

    private void checkFailed(Exception failed) {
        // Thread.interrupted() clears the flag rather than restoring it, matching
        // WhitelistMirrorService.syncNow(). This runs on a shared pool thread, and leaving it
        // interrupted would make the *next* unrelated task on that thread fail at its first
        // blocking call, arbitrarily far from here.
        Thread.interrupted();
        logger.debug("update check failed: " + rootMessage(failed));
    }

    /**
     * Checks, then installs if there is something newer.
     *
     * <p><strong>Blocking</strong> — the check plus a multi-megabyte download. Never throws; a
     * failure comes back as {@link InstallOutcome#failed(String)}, because every caller is a command
     * handler or a tunnel reply that has to print something either way.
     *
     * <h2>Live, or on restart</h2>
     *
     * <p>The release is always installed for the next restart, exactly as before hot-swap: the
     * running jar is what a restart loads, and a core swapped in live is a property of this process
     * only. On top of that, it is swapped in live (departure D87) when all of these hold:
     *
     * <ul>
     *   <li>the release came with a SHA-256 and the download matched it. A live swap runs the
     *       downloaded code at once, so a jar nothing can vouch for is installed for a restart and
     *       never swapped in; a jar that does not match is not installed at all;
     *   <li>the jar's embedded core matches the hash the build recorded next to it;
     *   <li>that core was built for this shell's contract. A release that changed the shell can only
     *       go in with a restart, and says so.
     * </ul>
     *
     * <p>The swap is returned as {@linkplain InstallOutcome#pendingSwap() pending}, never started
     * here: the caller requests it with {@link InstallOutcome#startSwap(Object)}, which says
     * whether it was accepted, and reports that.
     *
     * <h2>Only on this call's own check</h2>
     *
     * <p>The decision rests on the check made here and nothing earlier, so nobody has to run
     * {@code /hd version} first. A check that fails installs nothing and says so, rather than
     * falling back to what an older check found or claiming the server is up to date: neither is
     * known when the bot could not be asked.
     */
    public InstallOutcome updateNow() {
        // Always by hand (a command or a dashboard request), so past the bot's cache: installing
        // "the latest" must mean the release that was just published, not the one an hour ago.
        Published current;
        try {
            current = fetch(true);
        } catch (Exception failed) {
            checkFailed(failed);
            return InstallOutcome.failed("Could not check for a newer version of Heimdall, so "
                    + "nothing was installed: " + rootMessage(failed));
        }
        if (current == null) {
            return InstallOutcome.failed("The bot did not report a published release, so nothing "
                    + "was installed.");
        }
        if (!current.available) {
            return InstallOutcome.upToDate("Heimdall " + currentVersion + " is already the latest version.");
        }
        return install(current.release);
    }

    /**
     * Installs {@code release} for the next restart and offers its live swap, exactly as
     * {@link #updateNow()} does after its own check, without checking again.
     *
     * <p>For the automatic updater (departure D94), which acts on the release the periodic check
     * just published and has already applied its own rules to it. It must not re-check: the bot's
     * answer could change between the rules and the install, and the rules would then have vetted a
     * different release from the one installed.
     *
     * <p><strong>Blocking</strong>; never throws.
     */
    public InstallOutcome install(PluginRelease release) {
        if (release == null || Strings.isBlank(release.version())) {
            return InstallOutcome.failed("There is no release to install.");
        }
        if (installer == null || downloader == null) {
            return InstallOutcome.failed("This platform cannot install updates automatically.");
        }
        String version = Versions.normalize(release.version());
        synchronized (installLock) {
            if (installsRunning > 0) {
                // Two installs would race for the same jar and its backup (a /hd update while the
                // automatic one downloads, say), and the loser would fall back to a manual step.
                return InstallOutcome.failed(BUSY_MESSAGE);
            }
            installsRunning++;
        }
        InstallOutcome outcome;
        long stamp = 0L;
        try {
            outcome = installer.install(release, downloader);
            if (outcome == null) {
                return InstallOutcome.failed("The installer reported nothing for " + version + ".");
            }
            synchronized (installLock) {
                if (outcome.installed() && !outcome.needsManualStep()) {
                    installedForRestart = version;
                    installedForRestartTarget = outcome.target();
                    stamp = ++installs;
                }
            }
        } catch (Exception failed) {
            logger.warn("could not install " + version + ": " + rootMessage(failed));
            return InstallOutcome.failed("Update failed: " + rootMessage(failed));
        } finally {
            synchronized (installLock) {
                installsRunning--;
            }
        }
        try {
            return offerLiveSwap(release, version, outcome).stamped(stamp);
        } catch (Exception failed) {
            logger.warn("could not offer the live swap to " + version + ": " + rootMessage(failed));
            return outcome.stamped(stamp);
        }
    }

    /**
     * The version this process installed for the next restart, or {@code ""}.
     *
     * <p>A property of this core only: a live swap to it starts a core for which it is simply the
     * running version, and a restart applies it.
     */
    public String installedForRestart() {
        return installedForRestart;
    }

    /**
     * Counts every change to {@link #installedForRestart()}: an install, by hand or automatic, and
     * an undo. The automatic updater records it after its own install, so it can tell that the
     * restart install is still the one it made and not a later one an admin ran.
     */
    public long installCount() {
        synchronized (installLock) {
            return installs;
        }
    }

    /** Where {@link #installedForRestart()} was installed, or {@code null}. */
    public java.nio.file.Path installedForRestartTarget() {
        return installedForRestartTarget;
    }

    /**
     * Undoes this process's restart install at {@code target}; see {@link UpdateInstaller#revert}.
     *
     * @return whether the next restart loads the version that was running before; never throws
     */
    public boolean revertInstall(java.nio.file.Path target) {
        synchronized (installLock) {
            return revertLocked(target);
        }
    }

    /**
     * Undoes the restart install only if it is still the one stamped {@code stamp} (see {@link InstallOutcome#stamp()}) and no install is running, checked and
     * done under one lock. For the automatic updater, which may only undo its own installs.
     * Never throws.
     */
    public Revert revertInstallIf(long stamp) {
        synchronized (installLock) {
            if (stamp <= 0L || installs != stamp) {
                return Revert.NOT_OURS;
            }
            if (installsRunning > 0) {
                return Revert.BUSY;
            }
            // The stamp still being current means the recorded target is that install's own.
            return revertLocked(installedForRestartTarget) ? Revert.DONE : Revert.FAILED;
        }
    }

    /** Whether an install is running right now. */
    public boolean installing() {
        synchronized (installLock) {
            return installsRunning > 0;
        }
    }

    private boolean revertLocked(java.nio.file.Path target) {
        if (installer == null || target == null) {
            return false;
        }
        try {
            boolean reverted = installer.revert(target);
            if (reverted) {
                installedForRestart = "";
                installedForRestartTarget = null;
                installs++;
            }
            return reverted;
        } catch (Exception failed) {
            logger.warn("could not undo the install at " + target + ": " + rootMessage(failed));
            return false;
        }
    }

    /** Turns a restart install into a live swap too, when {@link #updateNow()}'s rules allow. */
    private InstallOutcome offerLiveSwap(
            PluginRelease release, String version, InstallOutcome outcome) {
        if (!outcome.installed() || outcome.target() == null || hotSwap == HotSwap.NONE) {
            return outcome;
        }
        if (release.sha256() == null) {
            logger.warn("Heimdall " + version + " was published without a SHA-256, so it was "
                    + "installed for the next restart and not swapped in live");
            return outcome.withMessage(outcome.message() + " No checksum was published for this "
                    + "release, so it cannot be verified and will not be swapped in live.");
        }
        HotSwap.Staged staged;
        try {
            staged = hotSwap.stage(outcome.target(), release.sha256());
        } catch (RuntimeException broken) {
            staged = HotSwap.Staged.refused("staging failed: " + rootMessage(broken));
        }
        if (!staged.swappable()) {
            logger.info("Heimdall " + version + " is installed for the next restart; it cannot be "
                    + "swapped in live: " + staged.problem());
            return outcome.withMessage(outcome.message() + " It cannot be swapped in live: "
                    + staged.problem() + ".");
        }
        if (outcome.needsManualStep()) {
            // The restart will not load it until it is moved, so the message must keep saying so.
            return outcome.withPendingSwap(staged, outcome.message());
        }
        return outcome.withPendingSwap(staged, "Downloaded and verified Heimdall " + version
                + ", and installed it for the next restart.");
    }

    // ── Scheduling ───────────────────────────────────────────────────────────

    /**
     * Starts the periodic check, running the first one immediately.
     *
     * <p>Immediately rather than after the first interval, because a server that has just started is
     * the one most likely to be behind — v2 waited a full twelve hours before its first check, so a
     * server restarted daily never checked at all.
     *
     * <p>{@code settings} is re-read <strong>on every tick</strong>, so switching
     * {@link UpdateSettings#checkEnabled()} off in the dashboard skips the next check without
     * needing a restart, and switching it back on resumes. The <em>interval</em> is deliberately
     * <strong>not</strong> re-read: the fixed rate is derived from the settings once, here, and
     * changing {@link UpdateSettings#checkIntervalHours()} does not take effect until the plugin
     * restarts. Re-scheduling on an interval change is out of scope for phase 1e, and the cost of
     * not doing it is bounded — the worst case is a check happening on yesterday's cadence.
     *
     * <p>Idempotent: a second call returns the same handle rather than starting a second timer.
     *
     * @return a handle that stops further checks; {@link Registration#NONE} if the scheduler is
     *     already shutting down
     */
    public synchronized Registration startPeriodicChecks(final Supplier<UpdateSettings> settings) {
        return startPeriodicChecks(settings, null);
    }

    /**
     * {@link #startPeriodicChecks(Supplier)}, running {@code afterCheck} after every tick whose check
     * ran, successful or not. The automatic updater's hook (departure D94); it reads what the check
     * published rather than being handed it, so a failed check leaves it acting on the last answer,
     * which is the same rule as everything else here.
     */
    public synchronized Registration startPeriodicChecks(
            final Supplier<UpdateSettings> settings, final Runnable afterCheck) {
        if (settings == null) {
            throw new IllegalArgumentException("a settings supplier is required");
        }
        if (started) {
            return periodic;
        }
        long intervalMs = Math.max(1L, currentInterval(settings));
        try {
            final ScheduledFuture<?> handle = scheduler.scheduleAtFixedRate(
                    guard(tick(settings, afterCheck)), 0L, intervalMs, TimeUnit.MILLISECONDS);
            started = true;
            periodic = Registration.once(new Runnable() {
                @Override
                public void run() {
                    handle.cancel(false);
                    stopped();
                }
            });
            logger.debug("update checks every " + intervalMs + "ms, starting now");
            return periodic;
        } catch (RejectedExecutionException e) {
            logger.debug("not scheduling update checks: the scheduler is shutting down");
            return Registration.NONE;
        }
    }

    /**
     * The line an admin joining the server should be shown, or {@code null} when there is nothing
     * to say.
     *
     * <p>Null unless notifications are on, a check has succeeded, and that check found something
     * newer. Cheap and non-blocking — safe on the join path.
     */
    public String joinNotice(UpdateSettings settings) {
        if (settings == null || !settings.notifyAdmins()) {
            return null;
        }
        String installed = installedForRestart;
        Published current = published;
        if (!installed.isEmpty()
                && (current.release == null
                        || !Versions.isNewer(current.release.version(), installed))) {
            return "Heimdall " + installed + " is installed and loads on the next restart (running "
                    + currentVersion + ").";
        }
        if (!current.checked || !current.available || current.release == null) {
            return null;
        }
        return "An update is available: " + currentVersion + " → "
                + Versions.normalize(current.release.version()) + ". Run /hd update to download it.";
    }

    // ── Internals ────────────────────────────────────────────────────────────

    private synchronized void stopped() {
        started = false;
        periodic = Registration.NONE;
    }

    /**
     * The interval to schedule at, from the supplier if it can answer and from the defaults if not.
     *
     * <p>The supplier is somebody else's code, reached at boot before remote config has necessarily
     * arrived. A throw here is not worth failing start-up over — the fallback is a twelve-hour
     * cadence, which is what the setting defaults to anyway — and the per-tick read (which
     * {@link #guard} covers) will see the real settings once they load.
     */
    private long currentInterval(Supplier<UpdateSettings> settings) {
        try {
            UpdateSettings current = settings.get();
            if (current != null) {
                return current.checkIntervalMs();
            }
        } catch (RuntimeException e) {
            logger.debug("could not read the update settings yet; scheduling at the default interval: "
                    + rootMessage(e));
        }
        return UpdateSettings.defaults().checkIntervalMs();
    }

    private Runnable tick(final Supplier<UpdateSettings> settings, final Runnable afterCheck) {
        return new Runnable() {
            @Override
            public void run() {
                UpdateSettings current = settings.get();
                if (current != null && !current.checkEnabled()) {
                    logger.debug("skipping the update check: it is switched off");
                    return;
                }
                checkNow();
                if (afterCheck != null) {
                    afterCheck.run();
                }
            }
        };
    }

    /**
     * Stops a throw from silently cancelling the repeat.
     *
     * <p>{@code scheduleAtFixedRate} drops a task that throws, without a word — see
     * {@code ModuleContextImpl.guard}. {@link #checkNow()} does not throw, but the settings supplier
     * is somebody else's code and can.
     */
    private Runnable guard(final Runnable task) {
        return new Runnable() {
            @Override
            public void run() {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    logger.error("the periodic update check failed", e);
                }
            }
        };
    }

    /** v2's banner, with {@code /hd update} in place of {@code /hwl update}. */
    private void announce(PluginRelease release) {
        logger.warn("================================================");
        logger.warn("  A new Heimdall version is available!");
        logger.warn("  Installed: " + currentVersion + "   Latest: " + Versions.normalize(release.version()));
        logger.warn("  Run '/hd update' to install it (live when it can be, otherwise on restart).");
        if (Strings.isNotBlank(release.htmlUrl())) {
            logger.warn("  Release notes: " + release.htmlUrl());
        }
        logger.warn("================================================");
    }

    private static String rootMessage(Throwable t) {
        Throwable current = t;
        String message = t.getMessage();
        while (current.getCause() != null) {
            current = current.getCause();
            if (current.getMessage() != null) {
                message = current.getMessage();
            }
        }
        return message != null ? message : t.getClass().getSimpleName();
    }

    /** The three facts a reader must never see a mixture of. See the class javadoc. */
    private static final class Published {

        static final Published NOTHING = new Published(null, false, false);

        final PluginRelease release;
        final boolean available;
        final boolean checked;

        Published(PluginRelease release, boolean available, boolean checked) {
            this.release = release;
            this.available = available;
            this.checked = checked;
        }
    }
}
