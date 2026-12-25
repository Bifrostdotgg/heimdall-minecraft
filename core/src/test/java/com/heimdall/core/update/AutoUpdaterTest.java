package com.heimdall.core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.http.model.PluginRelease;
import com.heimdall.core.log.RecordingLogger;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The automatic updater's rules, its swap timing, and its memory across cores (departure D94). */
class AutoUpdaterTest {

    private static final String CURRENT = "3.0.3";
    private static final String SHA = "ab12ab12ab12ab12ab12ab12ab12ab12ab12ab12ab12ab12ab12ab12ab12ab12";
    private static final long NOW = Instant.parse("2027-01-10T12:00:00Z").toEpochMilli();
    private static final String TWO_DAYS_AGO = "2027-01-08T12:00:00Z";
    private static final String AN_HOUR_AGO = "2027-01-10T11:00:00Z";

    @TempDir
    Path dir;

    private final RecordingLogger logger = new RecordingLogger(true);
    private final ScheduledThreadPoolExecutor unusedScheduler = new ScheduledThreadPoolExecutor(0);
    private final FakeInstaller installer = new FakeInstaller();
    private final FakeHotSwap hotSwap = new FakeHotSwap();
    private final List<String> told = new ArrayList<String>();
    private final AtomicReference<AutoUpdateMode> mode =
            new AtomicReference<AutoUpdateMode>(AutoUpdateMode.RESTART);
    private final Fleet fleet = new Fleet();
    private final AtomicBoolean empty = new AtomicBoolean(true);
    private final AtomicReference<PluginRelease> published = new AtomicReference<PluginRelease>();
    private long clock = NOW;

    @AfterEach
    void stop() {
        unusedScheduler.shutdownNow();
    }

    private UpdateService service(String running) {
        return new UpdateService(logger, running, new ReleaseSource() {
            @Override
            public CompletableFuture<PluginRelease> latestRelease(boolean fresh) {
                return CompletableFuture.completedFuture(published.get());
            }

            @Override
            public long joinTimeoutMs() {
                return 1000L;
            }
        }, installer, new UpdateDownloader(logger, DownloadPolicy.github()), unusedScheduler, hotSwap);
    }

    private AutoUpdateState state() {
        return new AutoUpdateState(logger, dir.resolve(AutoUpdateState.FILE));
    }

    private AutoUpdater auto(UpdateService service) {
        return auto(service, Runnable::run);
    }

    private AutoUpdater auto(UpdateService service, java.util.concurrent.Executor io) {
        return AutoUpdater.builder()
                .logger(logger)
                .service(service)
                .state(state())
                .mode(mode::get)
                .controls(() -> fleet)
                .nobodyOnline(empty::get)
                .clock(() -> clock)
                .ticker(() -> clock * 1_000_000L)
                .io(io)
                .admins(told::add)
                .commandLabel(() -> "hd")
                .build();
    }

    private static PluginRelease release(String version, String sha, String publishedAt) {
        return PluginRelease.builder()
                .version(version)
                .downloadUrl("https://github.com/Bifrostdotgg/heimdall-minecraft/releases/download/v"
                        + version + "/heimdall-whitelist-" + version + ".jar")
                .sha256(sha)
                .publishedAt(publishedAt)
                .build();
    }

    /** A checked service that sees {@code release} as the latest. */
    private UpdateService checked(PluginRelease release) {
        published.set(release);
        UpdateService service = service(CURRENT);
        service.checkNow();
        return service;
    }

    @Nested
    @DisplayName("which releases go in by themselves")
    class Rules {

        @Test
        @DisplayName("unset and off install nothing")
        void unsetAndOffInstallNothing() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            for (AutoUpdateMode quiet : new AutoUpdateMode[] {AutoUpdateMode.UNSET, AutoUpdateMode.OFF}) {
                mode.set(quiet);
                auto(service).afterCheck();
            }
            assertEquals(0, installer.calls.get());
        }

        @Test
        @DisplayName("a stable, checksummed release past its soak is installed for the restart")
        void eligibleReleaseInstalls() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));

            auto(service).afterCheck();

            assertEquals(1, installer.calls.get());
            assertEquals("3.1.0", service.installedForRestart());
            assertTrue(hotSwap.swaps.isEmpty(), "restart mode never swaps");
            assertTrue(told.get(0).contains("installed automatically"), told.toString());
        }

        @Test
        @DisplayName("a pre-release is never installed automatically, whatever the bot serves")
        void preReleaseRefused() {
            UpdateService service = checked(release("3.1.0-rc.1", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);

            auto.afterCheck();

            assertEquals(0, installer.calls.get());
            assertEquals("it is a pre-release", auto.refusal(service.latestRelease()));
        }

        @Test
        @DisplayName("a release without a checksum is refused")
        void noChecksumRefused() {
            UpdateService service = checked(release("3.1.0", null, TWO_DAYS_AGO));
            auto(service).afterCheck();
            assertEquals(0, installer.calls.get());
        }

        @Test
        @DisplayName("a release younger than a day waits, unless it is marked urgent")
        void soak() {
            UpdateService service = checked(release("3.1.0", SHA, AN_HOUR_AGO));
            AutoUpdater auto = auto(service);

            auto.afterCheck();
            assertEquals(0, installer.calls.get());

            fleet.urgent.add("3.1.0");
            auto.afterCheck();
            assertEquals(1, installer.calls.get());
        }

        @Test
        @DisplayName("an unknown publish time is refused rather than guessed")
        void unknownPublishTime() {
            UpdateService service = checked(release("3.1.0", SHA, null));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            assertEquals(0, installer.calls.get());
            assertTrue(auto.refusal(service.latestRelease()).contains("publish time"));
        }

        @Test
        @DisplayName("the fleet can pause every install and block one version")
        void fleetSwitches() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);

            fleet.paused = true;
            auto.afterCheck();
            assertEquals(0, installer.calls.get());

            fleet.paused = false;
            fleet.blocked.add("3.1.0");
            auto.afterCheck();
            assertEquals(0, installer.calls.get());

            fleet.blocked.clear();
            auto.afterCheck();
            assertEquals(1, installer.calls.get());
        }

        @Test
        @DisplayName("an installed release is not downloaded again at the next check")
        void notReinstalled() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            auto.afterCheck();
            assertEquals(1, installer.calls.get());
        }
    }

    @Nested
    @DisplayName("when the live swap runs")
    class Swaps {

        @Test
        @DisplayName("empty holds the swap while anyone is online, then swaps and records the attempt")
        void emptyWaitsForNobody() {
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);

            auto.afterCheck();
            assertEquals(1, installer.calls.get());
            assertTrue(hotSwap.swaps.isEmpty());
            assertTrue(told.get(0).contains("nobody is online"), told.toString());
            assertNull(state().attempt());

            assertFalse(auto.idleTick());
            empty.set(true);
            assertTrue(auto.idleTick());

            assertEquals(1, hotSwap.swaps.size());
            AutoUpdateState.Attempt attempt = state().attempt();
            assertNotNull(attempt, "the attempt must be on disk before the swap is asked for");
            assertEquals("3.1.0", attempt.version());
            assertEquals(CURRENT, attempt.from());
            assertFalse(auto.idleTick(), "one swap, not one a minute");
        }

        @Test
        @DisplayName("a swap the shell accepted but never carried out is recorded as failed")
        void lostSwap() {
            mode.set(AutoUpdateMode.LIVE);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            assertEquals(1, hotSwap.swaps.size());

            clock += AutoUpdater.SWAP_LOST_MS - 1;
            assertFalse(auto.idleTick());
            assertFalse(state().hasFailed("3.1.0"));

            clock += 2;
            auto.idleTick();

            assertTrue(state().hasFailed("3.1.0"));
            assertNull(state().attempt());
            assertEquals(1, installer.reverts.get());
            assertTrue(told.get(told.size() - 1).contains("did not happen"), told.toString());
            assertEquals(1, hotSwap.swaps.size(), "not tried again");
        }

        @Test
        @DisplayName("a download the restart will not load is reported, not swapped or claimed")
        void manualStep() {
            mode.set(AutoUpdateMode.LIVE);
            installer.manual = true;
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);

            auto.afterCheck();

            assertTrue(hotSwap.swaps.isEmpty());
            assertEquals("", service.installedForRestart());
            assertTrue(told.get(0).contains("needs a hand"), told.toString());
            assertTrue(auto.refusal(service.latestRelease()).contains("by hand"));
            auto.afterCheck();
            assertEquals(1, installer.calls.get(), "not downloaded again");
        }

        @Test
        @DisplayName("a version withdrawn after its restart install is undone")
        void withdrawnAfterRestartInstall() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            assertEquals("3.1.0", service.installedForRestart());

            fleet.blocked.add("3.1.0");
            auto.afterCheck();

            assertEquals(1, installer.reverts.get());
            assertEquals("", service.installedForRestart());
            assertTrue(told.get(told.size() - 1).contains("withdrew"), told.toString());
        }

        @Test
        @DisplayName("a withdrawn restart install is undone even while a newer hotfix soaks")
        void withdrawnWhileHotfixSoaks() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            assertEquals("3.1.0", service.installedForRestart());

            fleet.blocked.add("3.1.0");
            published.set(release("3.1.1", SHA, AN_HOUR_AGO));
            service.checkNow();
            auto.afterCheck();

            assertEquals(1, installer.reverts.get());
            assertEquals("", service.installedForRestart());
            assertEquals(1, installer.calls.get(), "the hotfix still waits out its soak");
        }

        @Test
        @DisplayName("an admin's own reinstall of a withdrawn version is left alone")
        void manualReinstallAfterWithdrawal() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            fleet.blocked.add("3.1.0");
            auto.afterCheck();
            assertEquals(1, installer.reverts.get());

            assertTrue(service.updateNow().installed());
            assertEquals("3.1.0", service.installedForRestart());
            auto.afterCheck();
            auto.afterCheck();

            assertEquals(1, installer.reverts.get(), "the manual install stays");
            assertEquals("3.1.0", service.installedForRestart());
        }

        @Test
        @DisplayName("a withdrawal waits while an automatic install is still running")
        void noWithdrawalMidInstall() {
            List<Runnable> queued = new ArrayList<Runnable>();
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service, queued::add);
            auto.afterCheck();
            queued.remove(0).run();
            assertEquals("3.1.0", service.installedForRestart());

            published.set(release("3.1.1", SHA, TWO_DAYS_AGO));
            service.checkNow();
            auto.afterCheck();
            assertEquals(1, queued.size(), "the 3.1.1 install is queued, not run");
            fleet.blocked.add("3.1.0");
            auto.afterCheck();

            assertEquals(0, installer.reverts.get());
            queued.remove(0).run();
            assertEquals("3.1.1", service.installedForRestart());
        }

        @Test
        @DisplayName("a held swap's withdrawal leaves an admin's later install alone")
        void heldSwapAfterManualInstall() {
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            assertTrue(hotSwap.swaps.isEmpty(), "held for an empty server");

            hotSwap.accept = false;
            assertTrue(service.updateNow().installed());
            int manualSwaps = hotSwap.swaps.size();
            hotSwap.accept = true;
            fleet.blocked.add("3.1.0");
            empty.set(true);

            assertFalse(auto.idleTick());
            assertFalse(auto.idleTick());
            auto.afterCheck();
            assertEquals(0, installer.reverts.get());
            assertEquals("3.1.0", service.installedForRestart());
            assertEquals(manualSwaps, hotSwap.swaps.size(), "the held swap is dropped, not run");
        }

        @Test
        @DisplayName("a held swap is dropped once an admin installs by hand")
        void heldSwapDroppedByManualInstall() {
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();

            hotSwap.accept = false;
            assertTrue(service.updateNow().installed());
            int manualSwaps = hotSwap.swaps.size();
            hotSwap.accept = true;
            empty.set(true);

            assertFalse(auto.idleTick());
            assertEquals(manualSwaps, hotSwap.swaps.size());
            assertNull(state().attempt());
        }

        @Test
        @DisplayName("installs are stamped, one runs at a time, and a revert needs a current stamp")
        void stamps() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            InstallOutcome first = service.install(published.get());
            assertEquals(1L, first.stamp());
            assertEquals(UpdateService.Revert.NOT_OURS, service.revertInstallIf(0L));
            assertEquals(UpdateService.Revert.NOT_OURS, service.revertInstallIf(2L));

            final List<Object> inside = new ArrayList<Object>();
            installer.during = () -> {
                inside.add(service.revertInstallIf(1L));
                inside.add(service.install(published.get()).message());
            };
            InstallOutcome second = service.install(published.get());
            assertEquals(UpdateService.Revert.BUSY, inside.get(0));
            assertTrue(inside.get(1).toString().contains("Another update"), inside.toString());
            assertEquals(2, installer.calls.get(), "the overlapping install never reached the jar");
            assertEquals(0, installer.reverts.get());

            assertEquals(2L, second.stamp());
            assertEquals(UpdateService.Revert.NOT_OURS, service.revertInstallIf(1L));
            assertEquals(UpdateService.Revert.DONE, service.revertInstallIf(2L));
            assertEquals("", service.installedForRestart());
            assertEquals(UpdateService.Revert.NOT_OURS, service.revertInstallIf(2L), "used up");
        }

        @Test
        @DisplayName("a mode change hands a held swap back to the restart, which a block withdraws")
        void modeChangeThenBlock() {
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();

            mode.set(AutoUpdateMode.RESTART);
            assertFalse(auto.idleTick());
            fleet.blocked.add("3.1.0");
            auto.afterCheck();

            assertEquals(1, installer.reverts.get());
            assertEquals("", service.installedForRestart());
        }

        @Test
        @DisplayName("a held swap's failed withdrawal is reported once")
        void heldWithdrawalReportedOnce() {
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();

            installer.canRevert = false;
            fleet.blocked.add("3.1.0");
            empty.set(true);
            auto.idleTick();
            auto.afterCheck();
            auto.afterCheck();

            long reports = told.stream().filter(line -> line.contains("withdrew")).count();
            assertEquals(1L, reports, told.toString());
        }

        @Test
        @DisplayName("a download needing a hand keeps the earlier automatic install withdrawable")
        void manualStepKeepsOwnership() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            assertEquals("3.1.0", service.installedForRestart());

            installer.manual = true;
            published.set(release("3.1.1", SHA, TWO_DAYS_AGO));
            service.checkNow();
            auto.afterCheck();
            assertEquals(2, installer.calls.get());
            assertEquals("3.1.0", service.installedForRestart());

            fleet.blocked.add("3.1.0");
            auto.afterCheck();
            assertEquals(1, installer.reverts.get());
        }

        @Test
        @DisplayName("a lost swap's undo held up by a running install happens once it finishes")
        void lostSwapRevertRetried() {
            mode.set(AutoUpdateMode.LIVE);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            assertEquals(1, hotSwap.swaps.size());

            clock += AutoUpdater.SWAP_LOST_MS + 1;
            installer.during = auto::idleTick;
            installer.fail = true;
            assertFalse(service.updateNow().installed(), "the admin's own install fails");
            installer.fail = false;
            assertEquals(0, installer.reverts.get());
            assertTrue(told.get(told.size() - 1).contains("once that finishes"), told.toString());

            auto.afterCheck();
            assertEquals(1, installer.reverts.get());
            assertTrue(told.get(told.size() - 1).contains("undone now"), told.toString());
            auto.afterCheck();
            assertEquals(1, installer.reverts.get(), "once");
        }

        @Test
        @DisplayName("a held swap waits while an admin's install is writing the jar")
        void heldSwapWaitsForInstall() {
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();

            empty.set(true);
            final boolean[] swapped = new boolean[1];
            installer.during = () -> swapped[0] = auto.idleTick();
            installer.fail = true;
            assertFalse(service.updateNow().installed());
            installer.fail = false;
            assertFalse(swapped[0]);
            assertTrue(hotSwap.swaps.isEmpty());

            assertTrue(auto.idleTick(), "the admin's install failed, so the held swap still applies");
        }

        @Test
        @DisplayName("a held swap set aside by a mode change comes back when the mode does")
        void parkedSwapResumes() {
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();

            mode.set(AutoUpdateMode.RESTART);
            assertFalse(auto.idleTick());
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(true);
            assertTrue(auto.idleTick());
            assertEquals(1, hotSwap.swaps.size());
        }

        @Test
        @DisplayName("an automatic install that collides with an admin's says nothing")
        void collisionIsSilent() {
            List<Runnable> queued = new ArrayList<Runnable>();
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service, queued::add);
            auto.afterCheck();
            assertEquals(1, queued.size());

            installer.during = () -> queued.remove(0).run();
            assertTrue(service.updateNow().installed());

            assertEquals(1, installer.calls.get());
            assertFalse(told.stream().anyMatch(line -> line.contains("failed")), told.toString());
        }

        @Test
        @DisplayName("a lost swap's held-up undo is retried by the minute tick, notice and all")
        void lostSwapRevertRetriedEveryMinute() {
            mode.set(AutoUpdateMode.LIVE);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();

            clock += AutoUpdater.SWAP_LOST_MS + 1;
            installer.during = auto::idleTick;
            installer.fail = true;
            assertFalse(service.updateNow().installed());
            installer.fail = false;
            assertTrue(auto.joinNotice(false).contains("once that finishes"));

            auto.idleTick();
            assertEquals(1, installer.reverts.get());
            assertTrue(auto.joinNotice(false).contains("undone now"), auto.joinNotice(false));
        }

        @Test
        @DisplayName("a mode change during the download still lets the swap come back later")
        void modeChangeDuringDownload() {
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            installer.during = () -> mode.set(AutoUpdateMode.RESTART);
            auto.afterCheck();
            assertTrue(told.get(told.size() - 1).contains("loads on the next restart"), told.toString());
            assertFalse(told.get(told.size() - 1).contains("nobody is online"), told.toString());

            mode.set(AutoUpdateMode.EMPTY);
            empty.set(true);
            assertTrue(auto.idleTick());
            assertEquals(1, hotSwap.swaps.size());
        }

        @Test
        @DisplayName("no automatic install is queued while an admin's install runs")
        void noQueueDuringManualInstall() {
            List<Runnable> queued = new ArrayList<Runnable>();
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service, queued::add);
            installer.during = auto::afterCheck;
            assertTrue(service.updateNow().installed());
            assertTrue(queued.isEmpty());
        }

        @Test
        @DisplayName("a retried undo that meets another running install tries again later")
        void lostSwapRevertRearmed() {
            mode.set(AutoUpdateMode.LIVE);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();

            clock += AutoUpdater.SWAP_LOST_MS + 1;
            installer.fail = true;
            installer.during = auto::idleTick;
            assertFalse(service.updateNow().installed(), "lost swap, undo held up");
            installer.during = auto::idleTick;
            assertFalse(service.updateNow().installed(), "retry held up again");
            installer.fail = false;
            assertEquals(0, installer.reverts.get());

            auto.idleTick();
            assertEquals(1, installer.reverts.get());
        }

        @Test
        @DisplayName("a plain restart install is not swapped in later by a mode change")
        void restartInstallNotParked() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            assertEquals("3.1.0", service.installedForRestart());

            mode.set(AutoUpdateMode.LIVE);
            assertFalse(auto.idleTick());
            assertTrue(hotSwap.swaps.isEmpty());
        }

        @Test
        @DisplayName("a manual reinstall over an automatic one is not withdrawn later")
        void manualReinstallOverAutomatic() {
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();
            assertEquals("3.1.0", service.installedForRestart());

            mode.set(AutoUpdateMode.OFF);
            assertTrue(service.updateNow().installed());
            fleet.blocked.add("3.1.0");
            auto.afterCheck();

            assertEquals(0, installer.reverts.get());
            assertEquals("3.1.0", service.installedForRestart());
        }

        @Test
        @DisplayName("a core still starting from a swap installs and swaps nothing until confirmed")
        void nothingBeforeConfirm() throws IOException {
            state().beginAttempt("3.1.0", CURRENT, dir.resolve("heimdall.jar"));
            published.set(release("3.1.1", SHA, TWO_DAYS_AGO));
            UpdateService service = service("3.1.0");
            service.checkNow();
            AutoUpdater auto = auto(service);
            auto.reconcileAtStart();

            auto.afterCheck();
            assertEquals(0, installer.calls.get());
            assertEquals("3.1.0", state().attempt().version());

            auto.confirmStarted();
            auto.afterCheck();
            assertEquals(1, installer.calls.get());
        }

        @Test
        @DisplayName("clearing an attempt by version leaves another swap's record alone")
        void conditionalClear() throws IOException {
            AutoUpdateState state = state();
            state.beginAttempt("3.1.0", CURRENT, dir.resolve("heimdall.jar"));
            state.clearAttempt("3.1.1");
            assertEquals("3.1.0", state.attempt().version());
            state.clearAttempt("v3.1.0");
            assertNull(state.attempt());
        }

        @Test
        @DisplayName("live swaps straight away with players online")
        void liveSwapsNow() {
            mode.set(AutoUpdateMode.LIVE);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));

            auto(service).afterCheck();

            assertEquals(1, hotSwap.swaps.size());
        }

        @Test
        @DisplayName("an online list that cannot be read is not an empty server")
        void unreadableOnlineList() {
            mode.set(AutoUpdateMode.EMPTY);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = AutoUpdater.builder().logger(logger).service(service).state(state())
                    .mode(mode::get).clock(() -> clock).io(Runnable::run).admins(told::add)
                    .nobodyOnline(() -> {
                        throw new IllegalStateException("main thread busy");
                    })
                    .build();

            auto.afterCheck();

            assertTrue(hotSwap.swaps.isEmpty());
        }

        @Test
        @DisplayName("a refused swap request forgets the attempt and tries again later")
        void refusedSwapRetries() {
            mode.set(AutoUpdateMode.LIVE);
            hotSwap.accept = false;
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);

            auto.afterCheck();
            assertEquals(1, hotSwap.swaps.size());
            assertNull(state().attempt(), "a swap that never started has nothing to answer");

            hotSwap.accept = true;
            assertTrue(auto.idleTick());
            assertEquals(2, hotSwap.swaps.size());
        }

        @Test
        @DisplayName("a version blocked after install is not swapped, and its install is undone")
        void blockedAfterInstall() {
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();

            fleet.blocked.add("3.1.0");
            empty.set(true);
            assertFalse(auto.idleTick());

            assertTrue(hotSwap.swaps.isEmpty());
            assertEquals(1, installer.reverts.get());
            assertTrue(told.get(told.size() - 1).contains("withdrew"), told.toString());
        }

        @Test
        @DisplayName("switching from empty to restart stops a held swap")
        void modeChangeStopsHeldSwap() {
            mode.set(AutoUpdateMode.EMPTY);
            empty.set(false);
            UpdateService service = checked(release("3.1.0", SHA, TWO_DAYS_AGO));
            AutoUpdater auto = auto(service);
            auto.afterCheck();

            mode.set(AutoUpdateMode.RESTART);
            empty.set(true);
            assertFalse(auto.idleTick());
            assertTrue(hotSwap.swaps.isEmpty());
        }
    }

    @Nested
    @DisplayName("answering a swap at the next start")
    class Reconcile {

        @Test
        @DisplayName("running the attempted version means it worked")
        void success() throws IOException {
            state().beginAttempt("3.1.0", CURRENT, dir.resolve("heimdall.jar"));
            published.set(release("3.1.0", SHA, TWO_DAYS_AGO));

            AutoUpdater started = auto(service("3.1.0"));
            started.reconcileAtStart();
            assertNotNull(state().attempt(), "not a success until the core has fully started");

            started.confirmStarted();

            assertNull(state().attempt());
            assertTrue(state().failedVersions().isEmpty());
            assertEquals(0, installer.reverts.get());
        }

        @Test
        @DisplayName("a new core that fails late in its start is rolled back and recorded as failed")
        void lateStartFailure() throws IOException {
            state().beginAttempt("3.1.0", CURRENT, dir.resolve("heimdall.jar"));
            // The new core gets as far as the updater, then throws before confirmStarted().
            auto(service("3.1.0")).reconcileAtStart();
            // The shell rolls back to the old core, which starts normally.
            AutoUpdater old = auto(service(CURRENT));
            old.reconcileAtStart();

            assertTrue(state().hasFailed("3.1.0"));
            assertEquals(1, installer.reverts.get());
            assertNull(state().attempt());
        }

        @Test
        @DisplayName("running the old version means it rolled back: remembered, undone, reported")
        void rollback() throws IOException {
            state().beginAttempt("3.1.0", CURRENT, dir.resolve("heimdall.jar"));
            published.set(release("3.1.0", SHA, TWO_DAYS_AGO));
            UpdateService restarted = service(CURRENT);
            AutoUpdater auto = auto(restarted);

            auto.reconcileAtStart();

            assertNull(state().attempt());
            assertTrue(state().hasFailed("3.1.0"));
            assertEquals(1, installer.reverts.get());
            assertTrue(told.get(0).contains("failed to start"), told.toString());
            assertNotNull(auto.standingNotice());
            assertTrue(auto.joinNotice(false).contains("failed to start"));

            // And it is never installed automatically again.
            restarted.checkNow();
            auto.afterCheck();
            assertEquals(0, installer.calls.get());
            assertTrue(auto.refusal(restarted.latestRelease()).contains("failed"));
        }

        @Test
        @DisplayName("an installed core that failed at boot is remembered, reported and not retried")
        void installedCoreFailed() {
            published.set(release("3.1.0", SHA, TWO_DAYS_AGO));
            UpdateService started = service(CURRENT);
            AutoUpdater auto = auto(started);

            auto.reconcileAtStart();
            auto.installedCoreFailed("");
            assertTrue(told.isEmpty(), told.toString());
            assertTrue(state().failedVersions().isEmpty());

            auto.installedCoreFailed("3.1.0");

            assertTrue(state().hasFailed("3.1.0"));
            assertTrue(told.get(0).contains("3.1.0 is installed but failed to start"), told.toString());
            assertTrue(auto.joinNotice(false).contains(CURRENT), "admins who join later are told too");
            assertEquals(0, installer.reverts.get(), "the installed jar may be the operator's own");
            started.checkNow();
            auto.afterCheck();
            assertEquals(0, installer.calls.get());

            published.set(release("3.1.1", SHA, TWO_DAYS_AGO));
            started.checkNow();
            auto.afterCheck();
            assertEquals(1, installer.calls.get(), "a later release still goes in by itself");
        }

        @Test
        @DisplayName("with no backup to restore, admins are told to check before restarting")
        void rollbackWithoutRevert() throws IOException {
            installer.canRevert = false;
            state().beginAttempt("3.1.0", CURRENT, dir.resolve("heimdall.jar"));

            auto(service(CURRENT)).reconcileAtStart();

            assertTrue(told.get(0).contains("Check plugins/"), told.toString());
        }
    }

    @Nested
    @DisplayName("the opt-in reminder")
    class Reminder {

        @Test
        @DisplayName("shown while unset, gone once any mode is chosen, off included")
        void onlyWhileUnset() {
            mode.set(AutoUpdateMode.UNSET);
            AutoUpdater auto = auto(service(CURRENT));
            assertTrue(auto.reminder().contains("/hd autoupdate empty"));
            assertTrue(auto.reminder().contains("/hd autoupdate off"));

            mode.set(AutoUpdateMode.OFF);
            assertNull(auto.reminder());
            assertNull(auto.joinNotice(true));
        }

        @Test
        @DisplayName("a joining admin gets it once a week, or with every update notice")
        void weeklyOnJoin() {
            mode.set(AutoUpdateMode.UNSET);
            AutoUpdater auto = auto(service(CURRENT));

            assertNotNull(auto.joinNotice(false));
            assertNull(auto.joinNotice(false), "the second join this week");
            assertNotNull(auto.joinNotice(true), "an update notice always carries it");

            clock += AutoUpdater.REMINDER_INTERVAL_MS;
            assertNotNull(auto.joinNotice(false));
        }

        @Test
        @DisplayName("the weekly pace survives a new core")
        void paceSurvivesASwap() {
            mode.set(AutoUpdateMode.UNSET);
            assertNotNull(auto(service(CURRENT)).joinNotice(false));
            assertNull(auto(service(CURRENT)).joinNotice(false));
        }
    }

    @Test
    @DisplayName("the soak is a day")
    void soakIsADay() {
        assertEquals(TimeUnit.HOURS.toMillis(24), AutoUpdater.SOAK_MS);
    }

    private static final class Fleet implements FleetControls {

        volatile boolean paused;
        final Set<String> blocked = new HashSet<String>();
        final Set<String> urgent = new HashSet<String>();

        @Override
        public boolean paused() {
            return paused;
        }

        @Override
        public boolean blocked(String version) {
            return blocked.contains(Versions.normalize(version));
        }

        @Override
        public boolean urgent(String version) {
            return urgent.contains(Versions.normalize(version));
        }
    }

    private final class FakeInstaller implements UpdateInstaller {

        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger reverts = new AtomicInteger();
        boolean canRevert = true;
        boolean manual;
        /** Runs inside install, while the install counts as running. */
        Runnable during;
        boolean fail;

        @Override
        public InstallOutcome install(PluginRelease release, UpdateDownloader downloader)
                throws IOException {
            calls.incrementAndGet();
            Runnable hook = during;
            if (hook != null) {
                during = null;
                hook.run();
            }
            if (fail) {
                throw new IOException("disk full");
            }
            return manual
                    ? InstallOutcome.manual(dir.resolve("heimdall-3.1.0.jar"), "Move it by hand.")
                    : InstallOutcome.installed(dir.resolve("heimdall.jar"), "Installed.");
        }

        @Override
        public boolean revert(Path target) {
            reverts.incrementAndGet();
            return canRevert;
        }
    }

    private static final class FakeHotSwap implements HotSwap {

        final List<Object> swaps = new ArrayList<Object>();
        volatile boolean accept = true;

        @Override
        public Staged stage(Path releaseJar, String expectedSha256) {
            return new Staged() {
                @Override
                public boolean swappable() {
                    return true;
                }

                @Override
                public String problem() {
                    return "";
                }

                @Override
                public String version() {
                    return "3.1.0";
                }

                @Override
                public boolean swap(Object audience) {
                    swaps.add(audience == null ? "console" : audience);
                    return accept;
                }
            };
        }
    }
}
