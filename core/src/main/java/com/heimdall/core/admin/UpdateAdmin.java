package com.heimdall.core.admin;

import com.heimdall.core.update.AutoUpdateMode;
import com.heimdall.core.update.InstallOutcome;
import java.io.IOException;
import java.util.Collections;
import java.util.List;

/**
 * The self-updater's operator surface: {@code /hd version} and {@code /hd update}.
 *
 * <p>An interface rather than a direct call into {@code com.heimdall.core.update} for one reason
 * that is not architectural purity — <strong>installing a jar is platform work</strong>. Paper drops
 * it into {@code plugins/update/} and applies it on restart; Velocity has no such folder and instead
 * exposes the running jar's own path, which is replaced in place with a data-directory fallback for
 * a file Windows has locked. The updater proper is platform-free and the installer behind it is not,
 * so the admin tree talks to the pair through one seam and neither half leaks into the other.
 *
 * <p>{@link #NONE} is what a build with no updater answers, and it is honest rather than silent:
 * {@code /hd update} says the feature is not available instead of appearing to do something.
 *
 * <h2>Threading</h2>
 *
 * <p>{@link #checkNow()} and {@link #updateNow(Object)} <strong>block</strong>: one on an HTTP
 * round trip, the other on that plus a jar download of up to 50 MB. Both belong on {@code heimdall-io}, never on
 * a server thread. Everything else is a volatile read.
 */
public interface UpdateAdmin {

    /** What a build with no self-updater answers. */
    UpdateAdmin NONE = new UpdateAdmin() {

        @Override
        public boolean isSupported() {
            return false;
        }

        @Override
        public String currentVersion() {
            return "";
        }

        @Override
        public boolean checkNow() {
            return false;
        }

        @Override
        public InstallOutcome updateNow(Object audience) {
            return InstallOutcome.failed("This build has no self-updater.");
        }

        @Override
        public boolean isUpdateAvailable() {
            return false;
        }

        @Override
        public String latestVersion() {
            return "";
        }
    };

    /** Whether an updater is wired up at all. */
    boolean isSupported();

    /** The version running now. */
    String currentVersion();

    /**
     * Asks the bot for the latest release and republishes the state. Blocking; never throws.
     *
     * @return whether something newer than {@link #currentVersion()} is published
     */
    boolean checkNow();

    /**
     * Checks and, if there is something newer, downloads and installs it, and requests the live
     * swap when the release qualifies for one (departure D87). Blocking; never throws.
     *
     * <p>Everything is per call: the sentence describes this call's install and whether this call's
     * swap was accepted, so it never claims a swap that is not happening.
     *
     * @param audience the platform sender a live swap's outcome is reported to, or {@code null}
     *
     * @return what happened, with one operator-facing sentence including the restart it needs;
     *     {@link InstallOutcome#installed()} says whether anything was installed
     */
    InstallOutcome updateNow(Object audience);

    /** Whether the last successful check found something newer. */
    boolean isUpdateAvailable();

    /** The newest published version, or {@code ""} before a successful check. */
    String latestVersion();

    // ── Automatic updates (departure D94). Defaults are "this build has none". ──

    /** The automatic update mode in force. */
    default AutoUpdateMode autoUpdateMode() {
        return AutoUpdateMode.UNSET;
    }

    /**
     * Stores {@code mode} in {@code bootstrap.yml}; it applies from the next check.
     *
     * @throws IOException if it could not be written, in which case nothing changed
     */
    default void setAutoUpdateMode(AutoUpdateMode mode) throws IOException {
        throw new IOException("this build has no automatic updater");
    }

    /** Checks now and lets the automatic updater act on the answer. Blocking. */
    default void runAutoUpdateNow() {
    }

    /** What {@code /hd autoupdate} prints, one line each. */
    default List<String> autoUpdateStatus() {
        return Collections.emptyList();
    }

    /** The opt-in reminder for a server that has not chosen, or {@code null}. */
    default String autoUpdateReminder() {
        return null;
    }
}
