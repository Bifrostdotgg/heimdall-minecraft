package com.heimdall.module.whitelist;

import com.heimdall.core.config.ServerRole;
import com.heimdall.core.http.ApiError;
import com.heimdall.core.http.model.ConnectionAction;
import com.heimdall.core.http.model.ConnectionAttemptResult;
import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.pipeline.Interceptor;
import com.heimdall.core.pipeline.LoginAttempt;
import com.heimdall.core.pipeline.Verdict;
import com.heimdall.core.roles.RoleSyncLoginSource;
import com.heimdall.core.text.Msg;
import com.heimdall.core.util.BypassList;
import com.heimdall.core.util.Strings;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The login gate: v2's order of checks, with v2's outcomes.
 *
 * <h2>The order, and why each step is where it is</h2>
 *
 * <ol>
 *   <li><strong>The module's own toggle.</strong> Redundant with {@code ModuleManager} almost
 *       always — a disabled module has no interceptor registered. Almost: a {@code config.push}
 *       notifies every listener, and nothing orders the manager's reconcile against anybody else's,
 *       so there is a window in which the toggle has flipped and the interceptor is still in the
 *       pipeline. One boolean read closes it.
 *   <li><strong>Role eligibility.</strong> A backend behind a gatekeeper must not re-run a decision
 *       the proxy already made, unless it is configured to. Checked here rather than through
 *       {@code roles()} because it is a <em>setting</em>, and a role excluded at registration time
 *       could not be turned back on without re-enabling the module.
 *   <li><strong>Bypass.</strong> A UUID list, not a permission: permissions are not attached during
 *       {@code AsyncPlayerPreLoginEvent}, so {@code heimdall.bypass} cannot gate a login however
 *       much an operator expects it to (issue #796 / MC-2).
 *   <li><strong>The mirror.</strong> A hit allows immediately and fires the background report.
 *   <li><strong>The bot.</strong> A miss blocks within the join budget and maps the answer.
 * </ol>
 *
 * <p>Every one of the first three returns {@link Verdict#abstain()}, not allow. Abstaining lets the
 * checks behind this one still run — the punishments gate this interceptor's priority leaves room
 * for, when it lands — whereas allowing would silently veto them. Departure D32.
 *
 * <h2>One path, two callers</h2>
 *
 * <p>{@link #evaluate} is the whole sequence, and {@link #intercept} is a one-line wrapper over it.
 * The other caller is {@code /hd test}, which runs it with {@code commit == false} so nothing is
 * written: no mirror extension, no verified record, no background report. That is deliberately the
 * same code rather than a reimplementation, because the states worth testing — a bypassed UUID, a
 * backend that abstains, a warm mirror during an outage, the configured fallback mode — are exactly
 * the ones a second implementation would get subtly wrong, and a diagnostic that disagrees with the
 * thing it is diagnosing is worse than no diagnostic.
 *
 * <h2>Failure is this class's problem, not the pipeline's</h2>
 *
 * <p>The fallback mode is applied <em>here</em>, in the catch, exactly as v2's was. That is
 * deliberate and departure D39 says why: "the bot is unreachable — admit or refuse?" is a policy a
 * server owner configures, and this is the only thing that knows a request failed rather than that
 * something unexpected happened. {@link #failureVerdict} stays at the default abstain and is a
 * backstop for a bug in this class, not the mechanism.
 *
 * <h2>Threading</h2>
 *
 * <p>Runs on whatever thread the platform delivers a login on — an async pre-login thread on both
 * supported platforms, which is the one place a network round trip is affordable. It blocks, on
 * purpose, and everything it blocks on is bounded. The probe path runs on {@code heimdall-io} from
 * a command handler, and is bounded by the same budget.
 */
final class WhitelistLoginInterceptor implements Interceptor<LoginAttempt> {

    /**
     * Where this sits in the login pipeline.
     *
     * <p>Deliberately not zero. Punishments — a ban check — belong <em>before</em> the whitelist: a
     * banned player should be told they are banned rather than that they are not whitelisted, and
     * asking the bot whether somebody may join is wasted work for somebody who may not. Leaving room
     * below means that gate can be added in a later phase without renumbering this one, which is the
     * kind of edit that silently reorders a decision nobody re-tested.
     */
    static final int PRIORITY = 100;

    private final HeimdallLogger logger;
    private final ServerRole role;
    private final Supplier<WhitelistSettings> settings;
    private final WhitelistMirrorService mirror;
    private final ConnectionAttemptReporter reporter;
    private final Supplier<Boolean> moduleEnabled;

    WhitelistLoginInterceptor(
            HeimdallLogger logger,
            ServerRole role,
            Supplier<WhitelistSettings> settings,
            WhitelistMirrorService mirror,
            ConnectionAttemptReporter reporter,
            Supplier<Boolean> moduleEnabled) {
        this.logger = logger;
        this.role = role;
        this.settings = settings;
        this.mirror = mirror;
        this.reporter = reporter;
        this.moduleEnabled = moduleEnabled;
    }

    @Override
    public Verdict intercept(LoginAttempt attempt) {
        return evaluate(attempt, true).verdict();
    }

    /**
     * Runs a player through the whole check, optionally without writing anything.
     *
     * @param commit whether to act on what it learns — extend the mirror, record a verified player,
     *     fire the background connection report. {@code false} makes the path read-only, so an
     *     operator asking whether somebody <em>can</em> join does not thereby cache them as somebody
     *     who did.
     */
    Outcome evaluate(LoginAttempt attempt, boolean commit) {
        WhitelistSettings current = settings.get();

        switch (skipFor(current, attempt.uuid())) {
            case SWITCHED_OFF:
                logger.debug(() -> "whitelist is switched off; abstaining for " + attempt.username());
                return Outcome.of(Verdict.abstain(), "the whitelist module is switched off");
            case GATEKEEPER_DECIDES:
                logger.debug(() -> "enforceOnBackend is off and this is a backend; the gatekeeper "
                        + "owns the decision for " + attempt.username());
                return Outcome.of(Verdict.abstain(),
                        "this is a backend and enforceOnBackend is off — the gatekeeper decides");
            case BYPASSED:
                logger.debug(() -> attempt.username() + " is on the bypass list; skipping the check");
                return Outcome.of(Verdict.abstain(), "their UUID is on the bypass list");
            case NONE:
            default:
                break;
        }

        if (mirror.isWhitelisted(attempt.uuid())) {
            // The common path on a pre-warmed server, and the one v2 shipped without a report on —
            // which is how role sync, the connection history and the join feed all stopped
            // happening for everybody who was already cached. See ConnectionAttemptReporter.
            if (commit) {
                mirror.refreshUsername(attempt.uuid(), attempt.username());
                if (reporter.isUsable()) {
                    reporter.reportAsync(attempt);
                } else {
                    // Checked BEFORE firing, not after. Without a guild the client would build
                    // /api/guilds//minecraft/connection-attempt — a malformed path, signed and
                    // sent, and 404'd — once per mirror hit. A server restarting mid-outage with a
                    // warm mirror is exactly the case: every returning player produces one, and
                    // none of them can possibly succeed.
                    logger.debug(() -> "not reporting " + attempt.username() + "'s mirror hit: this "
                            + "server has not resolved its guild yet");
                }
            }
            logger.debug(() -> "mirror hit for " + attempt.username());
            return Outcome.of(Verdict.allow(), "the local mirror holds them");
        }

        if (!reporter.isUsable()) {
            // No guild yet — this server is still discovering one, or was never set up. v2 refused
            // outright here; running the configured fallback is better, and with the default that
            // means the mirror still decides. Nothing has been asked, so there is no exception to
            // carry: the reason is stated instead.
            logger.warn("cannot check the whitelist for " + attempt.username()
                    + ": this server has not resolved its guild yet");
            return fallback(current, attempt, "no guild has been resolved yet", false);
        }

        try {
            ConnectionAttemptResult answer =
                    commit ? reporter.awaitCheck(attempt, false) : reporter.probe(attempt);
            return decide(current, attempt, answer, commit);
        } catch (Throwable failed) {
            // Throwable, not RuntimeException, and on this path the difference is a security one.
            // An Error escaping here does not reach some other handler that applies the policy — it
            // leaves the interceptor entirely, and Pipeline treats an interceptor that threw as
            // having abstained, so the login is ALLOWED. On a server configured apiFallbackMode:
            // deny that is precisely inverted: the operator asked to fail closed and a
            // NoClassDefFoundError fails open instead, silently, on every login.
            //
            // The same lesson the login and chat listeners already learned (D43/D44/D45), arriving
            // where it actually decides something.
            logger.warn("whitelist check failed for " + attempt.username() + ": "
                    + Strings.trimToEmpty(failed.getMessage()));
            return fallback(current, attempt, failed.getMessage(), !refusesThisServer(failed));
        }
    }

    /**
     * Whether the bot answered, and the answer was about this server's own credentials: a token it
     * does not accept, or one that belongs to no guild. That lasts until somebody fixes it, and it
     * may be deliberate, so it is not an outage to hold the old whitelist through.
     *
     * <p>Only an answer in the bot's own JSON counts. A proxy in front of it can answer 403 with a
     * page of its own while the bot is down, and those come out as {@code HTTP_403}.
     */
    private static boolean refusesThisServer(Throwable failed) {
        for (Throwable cause = failed; cause != null; cause = cause.getCause()) {
            if (cause instanceof ApiError) {
                ApiError answer = (ApiError) cause;
                return "NO_GUILD".equals(answer.code())
                        || ((answer.httpStatus() == 401 || answer.httpStatus() == 403)
                                && !answer.code().startsWith("HTTP_"));
            }
        }
        return false;
    }

    /**
     * The reasons this interceptor abstains without asking the bot, in the order it checks them.
     *
     * <p>An enum rather than three inline branches because two callers need the same answer:
     * {@link #evaluate} to decide a login, and {@link #coverageFor} to tell role sync whether that
     * login will have carried a {@code roleSync} block. Written once, so the two cannot drift: if a
     * fourth reason to skip the bot is ever added here, role sync learns about it for free rather
     * than silently losing the join-time sync for that player.
     */
    enum Skip { NONE, SWITCHED_OFF, GATEKEEPER_DECIDES, BYPASSED }

    private Skip skipFor(WhitelistSettings current, UUID uuid) {
        if (!Boolean.TRUE.equals(moduleEnabled.get())) {
            return Skip.SWITCHED_OFF;
        }
        if (role == ServerRole.ENFORCER && !current.enforceOnBackend()) {
            return Skip.GATEKEEPER_DECIDES;
        }
        if (BypassList.isBypassed(current.bypassUuids(), uuid.toString())) {
            return Skip.BYPASSED;
        }
        return Skip.NONE;
    }

    /**
     * What a login by this player does about their role snapshot, for role sync.
     *
     * <p>Each {@link Skip} maps to one answer: no skip means the login goes to the bot
     * ({@code DELIVERS}); a backend deferring to its gatekeeper is {@code DEFERS_TO_GATEKEEPER}, so
     * the gatekeeper stays the network's only caller; a bypassed player is {@code NOT_COVERED}; and
     * a module switched off (its config says so, even if this interceptor has not been unwound yet)
     * is {@code NO_LOGIN_CHECK}.
     *
     * <p>Reads the settings live, like {@link #evaluate}. It does not look at the mirror: a mirror
     * hit still fires the background report, and that report carries the {@code roleSync} block
     * too. It also does not ask whether a guild has resolved, because without one neither this
     * module nor role sync can reach the bot, so the answer makes no difference.
     */
    RoleSyncLoginSource.Coverage coverageFor(UUID uuid) {
        if (uuid == null) {
            return RoleSyncLoginSource.Coverage.NOT_COVERED;
        }
        switch (skipFor(settings.get(), uuid)) {
            case NONE:
                return RoleSyncLoginSource.Coverage.DELIVERS;
            case GATEKEEPER_DECIDES:
                return RoleSyncLoginSource.Coverage.DEFERS_TO_GATEKEEPER;
            case SWITCHED_OFF:
                return RoleSyncLoginSource.Coverage.NO_LOGIN_CHECK;
            case BYPASSED:
            default:
                return RoleSyncLoginSource.Coverage.NOT_COVERED;
        }
    }

    /**
     * Maps the bot's six outcomes.
     *
     * <p>All six, because a plugin that handles the first two mis-handles the rest in production —
     * and two of them are counter-intuitive enough to be worth naming here:
     *
     * <ul>
     *   <li>{@code existing_link} arrives with {@code whitelisted: true} <em>and</em> an auth code.
     *       v2 refused it, with the code in the kick message, and so does this: the player is being
     *       told how to claim an account that already exists, which is not something they can read
     *       while joining.
     *   <li>{@code show_auth_code} is also {@code whitelisted: true}, and must <strong>never</strong>
     *       be recorded in the mirror. Caching it means the next attempt is a mirror hit, the player
     *       is admitted without ever seeing a code, and they can never link — issue #796 / MC-4.
     * </ul>
     */
    private Outcome decide(
            WhitelistSettings current,
            LoginAttempt attempt,
            ConnectionAttemptResult result,
            boolean commit) {
        if (result.action() == ConnectionAction.SHOW_AUTH_CODE) {
            // Deliberately no mirror write on this branch. Both shapes that reach it — a pending
            // link and an existing-link offer — answer whitelisted:true, so a naive "cache if
            // whitelisted" is exactly the MC-4 lockout. And whatever the mirror still held from
            // before goes, or the next outage would admit somebody the bot is turning away.
            if (commit) {
                mirror.forget(attempt.uuid());
            }
            logger.info("refusing " + attempt.username() + " with a link code");
            return deny(result, "You need to link your Discord account before joining.",
                    "the bot wants them to link a Discord account first");
        }
        if (result.whitelisted()) {
            if (commit) {
                mirror.record(attempt.uuid(), attempt.username());
            }
            logger.debug(() -> "the bot allowed " + attempt.username());
            return Outcome.of(Verdict.allow(), "the bot allowed them");
        }
        if (commit) {
            mirror.forget(attempt.uuid());
        }
        if (result.action() == ConnectionAction.PENDING_APPROVAL) {
            // queuePosition is a nullable Integer on purpose (departure D1): the scheduled
            // auto-whitelist branch omits the key entirely, and v2 could not tell that from
            // "position zero", so it showed those players a queue position that did not exist. The
            // bot has already rendered whichever message applies, so nothing here has to choose.
            logger.info("refusing " + attempt.username() + ": approval pending"
                    + (result.hasQueuePosition() ? " (position " + result.queuePosition() + ")" : ""));
            return deny(result, "Your whitelist request is awaiting approval.",
                    "the bot says their request is awaiting approval")
                    .withQueuePosition(result.queuePosition());
        }
        if (result.revoked()) {
            // Same DENY as never-whitelisted, and worth a different log line: "you were whitelisted
            // and no longer are" is a different support conversation. Departure D6.
            logger.info("refusing " + attempt.username() + ": their whitelist was revoked");
            return deny(result, "Your whitelist access has been revoked.",
                    "the bot says their whitelist was revoked");
        }
        logger.info("refusing " + attempt.username() + ": not whitelisted");
        return deny(result, "You are not whitelisted on this server.",
                "the bot says they are not whitelisted");
    }

    /**
     * What happens when the bot could not be asked.
     *
     * <p>v2's three modes, unchanged. {@code whitelist-only} is the default and the interesting one:
     * it consults the mirror, which the pre-warm poll keeps as a complete copy of the whitelist — so
     * a bot redeploy is invisible to every whitelisted player rather than to the handful who
     * happened to connect recently. The copy stays usable here for longer than the mirror answers on
     * its own, because by this point the bot has been asked and did not answer: see
     * {@link WhitelistSettings#outageHoldHours()}.
     *
     * @param outage whether that longer copy may be used. False when the bot is there and refused
     *     this server, or was never asked because this server has no guild
     */
    private Outcome fallback(
            WhitelistSettings current, LoginAttempt attempt, String reason, boolean outage) {
        switch (current.apiFallbackMode()) {
            case ALLOW:
                logger.warn("admitting " + attempt.username() + " with the bot unreachable "
                        + "(apiFallbackMode: allow)");
                return Outcome.of(Verdict.allow(),
                        "the bot could not be asked (" + reason + ") and apiFallbackMode is allow");
            case DENY:
                logger.warn("refusing " + attempt.username() + " with the bot unreachable "
                        + "(apiFallbackMode: deny)");
                return Outcome.of(
                        Verdict.deny(Msg.legacy(colourise(current.apiUnavailableMessage()))),
                        "the bot could not be asked (" + reason + ") and apiFallbackMode is deny",
                        current.apiUnavailableMessage());
            case WHITELIST_ONLY:
            default:
                if (outage ? mirror.isHeldForOutage(attempt.uuid())
                        : mirror.isWhitelisted(attempt.uuid())) {
                    logger.warn("admitting " + attempt.username() + " from the mirror with the bot "
                            + "unreachable (" + reason + ")");
                    return Outcome.of(Verdict.allow(),
                            "the bot could not be asked (" + reason + ") and the mirror holds them");
                }
                logger.warn("refusing " + attempt.username() + ": the bot is unreachable and the "
                        + "mirror does not hold them (" + reason + ")");
                return Outcome.of(
                        Verdict.deny(Msg.legacy(colourise(current.apiUnavailableMessage()))),
                        "the bot could not be asked (" + reason
                                + ") and the mirror does not hold them",
                        current.apiUnavailableMessage());
        }
    }

    /**
     * The bot's message if it sent one, otherwise ours.
     *
     * <p>The bot renders every player-facing string — it holds the templates and has already
     * substituted {@code {player}}, {@code {code}}, {@code {position}} and {@code {reason}} into
     * them. The local text is only for the case where it did not answer at all, or answered without
     * one, which would otherwise be a kick screen with nothing on it.
     */
    private Outcome deny(ConnectionAttemptResult result, String localFallback, String stage) {
        String message = Strings.isNotBlank(result.message()) ? result.message() : localFallback;
        return Outcome.of(Verdict.deny(Msg.legacy(colourise(message))), stage, message);
    }

    /**
     * Accepts {@code &} as a colour prefix as well as {@code §}.
     *
     * <p>v2 did the same ({@code kickMessage.replace('&', '§')}) and the dashboard's templates are
     * written with ampersands, because that is what an operator can type into a web form. Without
     * this the codes reach the player as literal text.
     */
    private static String colourise(String message) {
        return message == null ? "" : message.replace('&', '§');
    }

    /**
     * A verdict, plus the two things a verdict cannot say.
     *
     * <p>The pipeline only ever wants {@link #verdict()} — allow, deny or abstain is the whole of
     * what a login needs. {@code /hd test} wants the rest, and it is the reason the command is worth
     * having: "denied" is rarely the interesting answer, while "denied by the fallback mode because
     * the bot could not be asked and the mirror does not hold them" tells an operator what to fix.
     *
     * <p>Package-private and immutable. Nothing outside this module sees it — the module translates
     * it into a {@link com.heimdall.core.admin.LoginProbe} on the way out, so core's admin tree does
     * not have to learn the interceptor's vocabulary.
     */
    static final class Outcome {

        private final Verdict verdict;
        private final String stage;
        private final String message;
        private final Integer queuePosition;

        private Outcome(Verdict verdict, String stage, String message, Integer queuePosition) {
            this.verdict = verdict;
            this.stage = stage;
            this.message = message;
            this.queuePosition = queuePosition;
        }

        static Outcome of(Verdict verdict, String stage) {
            return new Outcome(verdict, stage, "", null);
        }

        static Outcome of(Verdict verdict, String stage, String message) {
            return new Outcome(verdict, stage, message, null);
        }

        Outcome withQueuePosition(Integer position) {
            return new Outcome(verdict, stage, message, position);
        }

        Verdict verdict() {
            return verdict;
        }

        /** Which check decided, in the words an operator would use. */
        String stage() {
            return stage;
        }

        /** What the player would be shown, or {@code ""} when they would be admitted. */
        String message() {
            return message;
        }

        /** Their place in the approval queue, or {@code null} — absent and zero differ (D1). */
        Integer queuePosition() {
            return queuePosition;
        }
    }
}
