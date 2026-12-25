package com.heimdall.core.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.heimdall.core.http.model.ConfigImportResult;
import com.heimdall.core.http.model.ConnectionAttempt;
import com.heimdall.core.http.model.ConnectionAttemptResult;
import com.heimdall.core.http.model.LinkCodeResult;
import com.heimdall.core.http.model.OffenseReport;
import com.heimdall.core.http.model.OffenseResult;
import com.heimdall.core.http.model.OffenseType;
import com.heimdall.core.http.model.PendingLinkCode;
import com.heimdall.core.http.model.PluginRelease;
import com.heimdall.core.http.model.PunishmentImportRow;
import com.heimdall.core.http.model.ResolvedName;
import com.heimdall.core.http.model.RoleSyncDirective;
import com.heimdall.core.http.model.WhitelistSyncResult;
import com.heimdall.core.json.Payload;
import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.util.Strings;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * The bot's Minecraft API, one method per endpoint.
 *
 * <p><strong>Feature modules do not hold one of these.</strong> They reach the API through
 * {@link HeimdallApi}, which is the same client behind a gateway that answers usefully while this
 * server has no credentials or no guild yet. This class is core's, and core reconfigures it in
 * place rather than replacing it — see {@link #reconfigure} and departure D56.
 *
 * <h2>Threading contract</h2>
 *
 * <p>Every method returns immediately with a {@link CompletableFuture} and does its blocking work —
 * DNS, connect, read, and the retry sleeps — on the {@link Executor} handed to the constructor.
 * <strong>Nothing here ever touches the common {@code ForkJoinPool}</strong>: the executor-less
 * {@code *Async} overloads are banned by the conformance rules for exactly that reason, since the
 * common pool is shared with the server's own parallel work and is sized by core count, so on a
 * two-core VPS a handful of concurrent logins would starve it.
 *
 * <p>The client does <strong>not</strong> own that executor and never shuts it down — it is shared
 * with everything else Heimdall runs off-thread, and its lifecycle belongs to whoever created it.
 *
 * <h2>Bounding a blocking wait</h2>
 *
 * <p>A caller that blocks on a returned future must bound the wait on the budget <em>for that
 * endpoint</em> — not on a single timeout, and not on the login-path budget for all of them. Two
 * endpoints deliberately run with a much longer per-attempt timeout, so one number cannot cover
 * them:
 *
 * <table border="1">
 *   <caption>Which budget bounds which call</caption>
 *   <tr><th>Call</th><th>Wait at least</th></tr>
 *   <tr><td>{@link #connectionAttempt}, {@link #requestLinkCode},
 *       {@link #requestRoleSyncSnapshot}, {@link #offenseTypes}, {@link #offend}</td><td>{@link ApiSettings#joinTimeoutMs()}</td></tr>
 *   <tr><td>{@link #pendingLinkCode}</td><td>one attempt of {@link #PENDING_LINK_CODE_TIMEOUT_MS}
 *       (connect and read each)</td></tr>
 *   <tr><td>{@link #whitelistSync}</td><td>{@link ApiSettings#whitelistSyncJoinTimeoutMs()}</td></tr>
 *   <tr><td>{@link #latestRelease}</td><td>{@link ApiSettings#updateCheckJoinTimeoutMs()}</td></tr>
 * </table>
 *
 * <p>Bounding a whitelist-sync wait on the login-path budget abandons the request about thirty
 * seconds early at the defaults, which is issue #797 / MC-6 wearing a different hat.
 *
 * <h2>Failures</h2>
 *
 * <p>Futures complete exceptionally with {@link ApiError} when the bot answered and refused, and
 * with {@link java.io.UncheckedIOException} when it could not be reached at all. The two are worth
 * distinguishing: only the second is a reason to consider failing open.
 *
 * <h2>Reconfiguration</h2>
 *
 * <p>{@link #reconfigure(ApiSettings)} swaps a whole immutable settings object, so an in-flight
 * request either signs entirely with the old configuration or entirely with the new one. v2 wrote
 * seven separate volatile fields one at a time.
 */
public final class ApiClient {

    private final HeimdallLogger logger;
    private final Executor executor;
    private final RequestExecutor requests;

    private volatile ApiSettings settings;
    private volatile BedrockIdentityProvider bedrockIdentity = BedrockIdentityProvider.NONE;

    /**
     * @param logger where transport diagnostics go
     * @param settings the initial configuration; swap it later with {@link #reconfigure}
     * @param executor the pool every request runs on — typically {@code HeimdallExecutors.io()}
     */
    public ApiClient(HeimdallLogger logger, ApiSettings settings, Executor executor) {
        if (logger == null || settings == null || executor == null) {
            throw new IllegalArgumentException("logger, settings and executor are all required");
        }
        this.logger = logger;
        this.settings = settings;
        this.executor = executor;
        this.requests = new RequestExecutor(logger);
    }

    /** The current settings. */
    public ApiSettings settings() {
        return settings;
    }

    /** Replaces the settings wholesale. Visible to in-flight workers immediately. */
    public void reconfigure(ApiSettings replacement) {
        if (replacement == null) {
            throw new IllegalArgumentException("settings are required");
        }
        this.settings = replacement;
        logger.debug(() -> "ApiClient reconfigured: " + replacement);
    }

    /**
     * Worst-case wall clock for one <strong>login-path</strong> request including retries — see
     * {@link ApiSettings#overallTimeoutMs()}. Reflects the most recent {@link #reconfigure}.
     *
     * <p>Does not cover {@link #whitelistSync} or {@link #latestRelease}; see the class javadoc for
     * which budget bounds which call.
     */
    public long getOverallTimeoutMs() {
        return settings.overallTimeoutMs();
    }

    /**
     * Installs the resolver used to enrich player-identifying requests with Bedrock identity.
     *
     * <p>Defaults to {@link BedrockIdentityProvider#NONE}. Platform modules install the reflective
     * Floodgate implementation when Floodgate is present.
     */
    public void setBedrockIdentityProvider(BedrockIdentityProvider provider) {
        this.bedrockIdentity = provider == null ? BedrockIdentityProvider.NONE : provider;
    }

    // ── Endpoints ────────────────────────────────────────────────────────────

    /**
     * Resolves this server's guild from its API key.
     *
     * <p>The one endpoint that is <strong>not</strong> guild-scoped, because a plugin calling it does
     * not yet know its guild — which is the entire point. The bot authenticates it inline, ahead of
     * the middleware that would otherwise want a guild in the path.
     *
     * <p>{@code bootstrap.yml} deliberately has no {@code guildId} to configure: an operator pasting
     * a token should not also have to find a snowflake, and a guild id typed in by hand that
     * disagrees with the token produces a server that signs perfectly and reads somebody else's
     * configuration. The token knows which guild it belongs to, so the token is asked.
     *
     * <p>{@code X-Token-Id} rides along when the bootstrap carries one. It is optional: the
     * signature is what authenticates, and a token issued before that field existed still has to be
     * able to resolve.
     *
     * @return the guild id, never blank — a blank answer raises {@link ApiError} rather than
     *     resolving to an empty guild that every later path would sign requests for
     */
    public CompletableFuture<String> identify() {
        return async(() -> {
            ApiSettings current = settings;
            HttpCall call = HttpCall.post("/api/minecraft/identify", "{}", current.timeoutMs());
            if (Strings.isNotBlank(current.tokenId())) {
                call = call.withHeader("X-Token-Id", current.tokenId());
            }
            return ApiResponses.identify(requests.execute(current, call));
        });
    }

    /** {@code POST connection-attempt} — should this player be let in, and what should they be told? */
    public CompletableFuture<ConnectionAttemptResult> connectionAttempt(ConnectionAttempt attempt) {
        if (attempt == null) {
            throw new IllegalArgumentException("attempt is required");
        }
        return async(() -> {
            ApiSettings current = settings;
            JsonObject body = new JsonObject();
            body.addProperty("username", attempt.username());
            body.addProperty("uuid", attempt.uuid());
            body.addProperty("ip", attempt.ip());
            body.addProperty("serverIp", attempt.serverIp());
            body.addProperty("serverId", current.serverId());
            body.addProperty("currentlyWhitelisted", attempt.currentlyWhitelisted());
            // Omitted, not emptied, when unknown: see ConnectionAttempt#currentGroups.
            List<String> currentGroups = attempt.currentGroups();
            if (currentGroups != null) {
                JsonArray groups = new JsonArray();
                for (String group : currentGroups) {
                    groups.add(group);
                }
                body.add("currentGroups", groups);
            }
            addBedrockIdentity(body, attempt.uuid());

            return ApiResponses.connectionAttempt(requests.execute(current,
                    HttpCall.post(guildPath(current, "connection-attempt"), body.toString(),
                            current.timeoutMs())));
        });
    }

    /** {@code POST request-link-code} — mint a linking code, or report an existing link. */
    public CompletableFuture<LinkCodeResult> requestLinkCode(String username, String uuid) {
        if (Strings.isBlank(username) || Strings.isBlank(uuid)) {
            throw new IllegalArgumentException("username and uuid are required");
        }
        return async(() -> {
            ApiSettings current = settings;
            JsonObject body = new JsonObject();
            // Verbatim, not lower-cased. link.ts writes minecraftUsername straight from this body,
            // so v2's normalisation rewrote every linked player's name in the bot's database.
            body.addProperty("username", username.trim());
            body.addProperty("uuid", uuid.trim());
            addBedrockIdentity(body, uuid.trim());

            return ApiResponses.linkCode(requests.execute(current,
                    HttpCall.post(guildPath(current, "request-link-code"), body.toString(),
                            current.timeoutMs())));
        });
    }

    /**
     * The connect and read timeout for {@link #pendingLinkCode}, each, in milliseconds.
     *
     * <p>Shorter than the login path's and never retried, because the join check that makes this
     * call holds a {@code heimdall-io} thread while it waits and is worth less than anything else
     * on that pool.
     */
    public static final int PENDING_LINK_CODE_TIMEOUT_MS = 2_000;

    /**
     * {@code POST pending-link-code}: the code a link the player started in Discord is waiting on,
     * if there is one.
     *
     * <p>Read-only on the bot: it reports a code minted when the player pressed "link" in Discord
     * and never mints one itself, which is what makes it safe to ask on every join. The body is
     * built exactly as {@link #requestLinkCode}'s, Bedrock fields included, so the bot finds the
     * same player by the same rules.
     *
     * <p>A {@code 404} is {@link PendingLinkCode#none()}, for the same two reasons as
     * {@link #requestRoleSyncSnapshot}: a bot older than the plugin has no such route, and a guild
     * without the Minecraft integration answers {@code NOT_CONFIGURED}. Every other failure
     * completes the future exceptionally, and the one caller treats that as nothing pending too;
     * the difference is only what an operator reading a debug log can tell apart.
     */
    public CompletableFuture<PendingLinkCode> pendingLinkCode(String username, String uuid) {
        if (Strings.isBlank(username) || Strings.isBlank(uuid)) {
            throw new IllegalArgumentException("username and uuid are required");
        }
        return async(() -> {
            ApiSettings current = settings;
            // One short attempt. This runs on heimdall-io for every join, beside connection
            // attempts and show_link_code, and a prompt is a nicety: a slow bot must cost the pool
            // one bounded wait per join, never a retry loop of full-length ones.
            ApiSettings once = current.toBuilder().retries(1).build();
            JsonObject body = new JsonObject();
            // Verbatim, for the same reason as request-link-code (departure D8).
            body.addProperty("username", username.trim());
            body.addProperty("uuid", uuid.trim());
            addBedrockIdentity(body, uuid.trim());
            try {
                return ApiResponses.pendingLinkCode(requests.execute(once,
                        HttpCall.post(guildPath(current, "pending-link-code"), body.toString(),
                                Math.min(current.timeoutMs(), PENDING_LINK_CODE_TIMEOUT_MS))));
            } catch (ApiError refused) {
                if (refused.httpStatus() == 404) {
                    return PendingLinkCode.none();
                }
                throw refused;
            }
        });
    }

    /**
     * {@code POST role-sync/snapshot}: the player's role-sync directive, asked for on its own.
     *
     * <p>The same tri-state block that rides on a {@code connection-attempt} answer, read by the
     * same parser, for a server that does not make that call: one whose whitelist module is off, or
     * which is not the component deciding logins. See {@code HeimdallRoleSyncModule} for when it is
     * sent; the rule is that a login costs exactly one bot call, never two.
     *
     * <h2>"No answer" is {@link RoleSyncDirective#absent()}, and a broken bot is not</h2>
     *
     * <p>A {@code 404} maps to absent: it is what a bot without this route answers (an older bot
     * than the plugin is an ordinary state during a rollout), and what a guild without the Minecraft
     * integration gets ({@code NOT_CONFIGURED}). Both mean "there is no snapshot to apply", which is
     * exactly what absent says. An unknown player is not a 404: the bot answers
     * {@code roleSync: null}, which the parser already reads as absent.
     *
     * <p>Only a 404. A {@code success: false} body on a 2xx stays the loud failure
     * {@code Envelopes.unwrap} makes it (departure D5), and every other refusal (a {@code 401}, a
     * {@code 400}, a {@code 5xx} that outlived its retries) and every transport failure still
     * completes the future exceptionally. The caller
     * does nothing in either case, so the player sees no difference, but an operator reading the log
     * needs to be able to tell "no snapshot" from "the bot rejected our signature".
     *
     * <h2>{@code currentGroups} is optional, and absent is not the same as empty</h2>
     *
     * <p>The groups the player holds in LuckPerms right now, as on {@code connection-attempt}: the
     * bot uses them for its background refresh and its RCON diff. The bot reads the two ways of
     * saying nothing differently: a <strong>missing</strong> key means "unknown", so it does no diff
     * and writes no audit row, while an <strong>empty list</strong> means "holds no groups" and is
     * diffed against. {@code null} here omits the key, and is what a caller passes when it could not
     * read the groups; passing an empty list instead would be the false diff of issue #796 / MC-11.
     *
     * @param currentGroups the player's LuckPerms groups, or {@code null} when they are not known
     */
    public CompletableFuture<RoleSyncDirective> requestRoleSyncSnapshot(
            String username, String uuid, List<String> currentGroups) {
        if (Strings.isBlank(username) || Strings.isBlank(uuid)) {
            throw new IllegalArgumentException("username and uuid are required");
        }
        return async(() -> {
            ApiSettings current = settings;
            JsonObject body = new JsonObject();
            body.addProperty("uuid", uuid.trim());
            // Verbatim, for the same reason as request-link-code (departure D8).
            body.addProperty("username", username.trim());
            if (currentGroups != null) {
                JsonArray groups = new JsonArray();
                for (String group : currentGroups) {
                    groups.add(group);
                }
                body.add("currentGroups", groups);
            }
            // isBedrock, bedrockGamertag and bedrockXuid for a Floodgate player, exactly as on
            // connection-attempt: the bot's username fallback classifies the platform from them.
            addBedrockIdentity(body, uuid.trim());
            try {
                return ApiResponses.roleSyncSnapshot(requests.execute(current,
                        HttpCall.post(guildPath(current, "role-sync/snapshot"), body.toString(),
                                current.timeoutMs())));
            } catch (ApiError refused) {
                if (refused.httpStatus() == 404) {
                    return RoleSyncDirective.absent();
                }
                throw refused;
            }
        });
    }

    /** {@code GET players/resolve} — UUID for an offline or never-seen-this-session Java name. */
    public CompletableFuture<ResolvedName> resolveName(String name) {
        if (Strings.isBlank(name)) {
            throw new IllegalArgumentException("a name is required");
        }
        return async(() -> {
            ApiSettings current = settings;
            String encoded;
            try {
                encoded = URLEncoder.encode(name.trim(), StandardCharsets.UTF_8.name());
            } catch (java.io.UnsupportedEncodingException e) {
                throw new IllegalStateException(e);
            }
            return ApiResponses.resolvedName(requests.execute(current,
                    HttpCall.get(guildPath(current, "players/resolve?name=" + encoded),
                            current.timeoutMs())));
        });
    }

    /** {@code GET offense-types} — the configured offense categories, for tab completion and display. */
    public CompletableFuture<List<OffenseType>> offenseTypes() {
        return async(() -> {
            ApiSettings current = settings;
            return ApiResponses.offenseTypes(requests.execute(current,
                    HttpCall.get(guildPath(current, "offense-types"), current.timeoutMs())));
        });
    }

    /**
     * {@code POST offend}: record an offense and receive the escalated punishment to apply.
     *
     * <p>Every attempt carries the report's {@code opId}, and the bot answers a repeat of one it
     * has recorded without adding to the player's total. A report without an id gets one attempt,
     * because the bot could not tell its retry from a second offense.
     */
    public CompletableFuture<OffenseResult> offend(OffenseReport report) {
        if (report == null) {
            throw new IllegalArgumentException("report is required");
        }
        return async(() -> {
            ApiSettings current = settings;
            JsonObject body = new JsonObject();
            body.addProperty("targetUuid", report.targetUuid());
            body.addProperty("targetUsername", report.targetUsername());
            body.addProperty("offenseSlug", report.offenseSlug());
            addIfPresent(body, "issuedByUuid", report.issuedByUuid());
            addIfPresent(body, "issuedByUsername", report.issuedByUsername());
            addIfPresent(body, "notes", report.notes());
            addIfPresent(body, "opId", report.opId());

            ApiSettings budget = report.opId() == null
                    ? current.toBuilder().retries(1).build() : current;
            return ApiResponses.offense(requests.execute(budget,
                    HttpCall.post(guildPath(current, "offend"), body.toString(), current.timeoutMs())));
        });
    }

    /**
     * {@code POST cases/:number/notes}: add a note to a case from {@code /hd case note}.
     *
     * <p>One attempt, not the usual retry budget. A note is not idempotent, and a read timeout
     * after the bot has saved it would otherwise post it again; a failed note says so and the
     * moderator types it again, which costs less than a duplicate on the case.
     *
     * <p>{@code includeHidden} is sent only when it is true, and only ever because the author holds
     * {@code heimdall.punishments.hidden}, the same rule as the lookups below. The bot only lets the
     * note reach a Minecraft case either way.
     */
    public CompletableFuture<JsonObject> addCaseNote(
            final int caseNumber, final String authorUuid, final String authorName,
            final String text, final boolean includeHidden) {
        if (caseNumber < 1) throw new IllegalArgumentException("a case number is required");
        if (Strings.isBlank(authorUuid)) throw new IllegalArgumentException("authorUuid is required");
        return async(() -> {
            ApiSettings current = settings;
            ApiSettings once = current.toBuilder().retries(1).build();
            JsonObject body = new JsonObject();
            body.addProperty("authorUuid", authorUuid);
            addIfPresent(body, "authorName", authorName);
            body.addProperty("text", text == null ? "" : text);
            if (includeHidden) {
                body.addProperty("includeHidden", Boolean.TRUE);
            }
            RawResponse response = requests.execute(once,
                    HttpCall.post(guildPath(current, "cases/" + caseNumber + "/notes"),
                            body.toString(), current.timeoutMs()));
            return Envelopes.unwrapObject(response.status(), response.body());
        });
    }

    public CompletableFuture<JsonObject> issuePunishment(JsonObject body) {
        if (body == null) throw new IllegalArgumentException("body is required");
        return async(() -> {
            ApiSettings current = settings;
            RawResponse response = requests.execute(current,
                    HttpCall.post(guildPath(current, "punishments"), body.toString(), current.timeoutMs()));
            return Envelopes.unwrapObject(response.status(), response.body());
        });
    }

    public CompletableFuture<JsonObject> issuePunishment(Payload body) {
        return issuePunishment(payloadObject(body));
    }

    public CompletableFuture<JsonObject> revokePunishment(String id, JsonObject body) {
        if (Strings.isBlank(id)) throw new IllegalArgumentException("id is required");
        return async(() -> {
            ApiSettings current = settings;
            String json = body == null ? "{}" : body.toString();
            RawResponse response = requests.execute(current,
                    HttpCall.post(guildPath(current, "punishments/" + encodePath(id) + "/revoke"),
                            json, current.timeoutMs()));
            return Envelopes.unwrapObject(response.status(), response.body());
        });
    }

    public CompletableFuture<JsonObject> revokePunishment(String id, Payload body) {
        return revokePunishment(id, payloadObject(body));
    }

    /**
     * Revoke by mongo id when the payload carries a real one, otherwise
     * {@code POST punishments/revoke} filtered by type, targetUuid and ipDigest.
     */
    public CompletableFuture<JsonObject> revokePunishment(Payload body) {
        Payload payload = body == null ? Payload.empty() : body;
        String id = payload.string("id", "");
        if (Strings.isNotBlank(id) && !id.startsWith("local-")) {
            return revokePunishment(id, payload);
        }
        return async(() -> {
            ApiSettings current = settings;
            RawResponse response = requests.execute(current,
                    HttpCall.post(guildPath(current, "punishments/revoke"),
                            payload.toJson(), current.timeoutMs()));
            return Envelopes.unwrapObject(response.status(), response.body());
        });
    }

    public CompletableFuture<JsonObject> importPunishmentRows(java.util.List<PunishmentImportRow> rows) {
        return importPunishmentRows(rows, false, null);
    }

    /**
     * {@code POST punishments/import}, as a preview when {@code dryRun} is set: the bot runs the
     * same matching and writes nothing. {@code runId} names the run every batch belongs to, which
     * is how a preview's counts across batches come out as the counts a real run would produce. A
     * bot older than the preview ignores both fields, so only send {@code dryRun} to a bot that
     * asked for a preview ({@code punish.import} with {@code dryRun}).
     */
    public CompletableFuture<JsonObject> importPunishmentRows(java.util.List<PunishmentImportRow> rows,
            boolean dryRun, String runId) {
        JsonArray array = new JsonArray();
        if (rows != null) {
            for (PunishmentImportRow row : rows) {
                if (row == null || row.type == null) continue;
                JsonObject o = new JsonObject();
                o.addProperty("type", row.type);
                if (row.targetUuid != null) o.addProperty("targetUuid", row.targetUuid);
                if (row.targetName != null) o.addProperty("targetName", row.targetName);
                if (row.ipDigest != null) o.addProperty("ipDigest", row.ipDigest);
                if (row.reason != null) o.addProperty("reason", row.reason);
                if (row.durationSeconds != null) o.addProperty("durationSeconds", row.durationSeconds);
                if (row.durationMinutes != null) o.addProperty("durationMinutes", row.durationMinutes);
                o.addProperty("silent", row.silent);
                if (row.issuedByName != null) o.addProperty("issuedByName", row.issuedByName);
                if (row.issuedByUuid != null) o.addProperty("issuedByUuid", row.issuedByUuid);
                if (row.issuedAtMillis > 0) o.addProperty("issuedAt", row.issuedAtMillis);
                o.addProperty("importProvider", "litebans");
                if (row.importProviderId != null) o.addProperty("importProviderId", row.importProviderId);
                o.addProperty("active", row.active);
                if (!row.active && row.revokedBy != null) {
                    o.addProperty("revokedBy", row.revokedBy);
                    if (row.revokeReason != null) o.addProperty("revokeReason", row.revokeReason);
                    if (row.revokedAtMillis > 0) o.addProperty("revokedAt", row.revokedAtMillis);
                }
                array.add(o);
            }
        }
        JsonObject body = new JsonObject();
        body.add("rows", array);
        if (dryRun) body.addProperty("dryRun", true);
        if (Strings.isNotBlank(runId)) body.addProperty("runId", runId);
        return importPunishments(body);
    }

    /**
     * {@code POST punishments/{id}/delivered}: this server showed the player that warn. The bot
     * marks it, and the player's older warns, as delivered, tells the other servers, and leaves them
     * out of the next sync. Always 200 on a bot that has the route; an older bot answers 404.
     */
    public CompletableFuture<JsonObject> markWarnDelivered(String id) {
        if (Strings.isBlank(id)) throw new IllegalArgumentException("id is required");
        return async(() -> {
            ApiSettings current = settings;
            RawResponse response = requests.execute(current,
                    HttpCall.post(guildPath(current, "punishments/" + encodePath(id) + "/delivered"),
                            "{}", current.timeoutMs()));
            return Envelopes.unwrapObject(response.status(), response.body());
        });
    }

    public CompletableFuture<RawResponse> listPunishments(
            String type, String uuid, Boolean active, int limit) {
        return listPunishments(type, uuid, active, limit, false);
    }

    /**
     * {@code GET punishments}, optionally asking for hidden rows as well.
     *
     * <p>{@code includeHidden} is sent only when it is true, and only ever because the player who
     * typed the lookup holds {@code heimdall.punishments.hidden}. Omitted, the bot leaves hidden
     * rows out, which is also what an older bot that has never heard of the flag does - so the
     * parameter can only ever widen an answer, never accidentally be the thing that hides one.
     */
    public CompletableFuture<RawResponse> listPunishments(
            String type, String uuid, Boolean active, int limit, boolean includeHidden) {
        return async(() -> {
            ApiSettings current = settings;
            StringBuilder path = new StringBuilder("punishments?limit=");
            path.append(Math.min(200, Math.max(1, limit)));
            if (Strings.isNotBlank(type)) {
                path.append("&type=").append(encodeQuery(type));
            }
            if (Strings.isNotBlank(uuid)) {
                path.append("&uuid=").append(encodeQuery(uuid));
            }
            if (active != null) {
                path.append("&active=").append(active.booleanValue());
            }
            if (includeHidden) {
                path.append("&includeHidden=true");
            }
            return requests.execute(current,
                    HttpCall.get(guildPath(current, path.toString()), current.timeoutMs()));
        });
    }

    public CompletableFuture<RawResponse> playerPunishments(String uuid) {
        return playerPunishments(uuid, false);
    }

    /** {@code GET punishments/player/:uuid}, optionally asking for hidden rows as well. */
    public CompletableFuture<RawResponse> playerPunishments(String uuid, boolean includeHidden) {
        if (Strings.isBlank(uuid)) {
            throw new IllegalArgumentException("uuid is required");
        }
        return async(() -> {
            ApiSettings current = settings;
            String path = "punishments/player/" + encodePath(uuid.trim());
            if (includeHidden) {
                path = path + "?includeHidden=true";
            }
            return requests.execute(current,
                    HttpCall.get(guildPath(current, path), current.timeoutMs()));
        });
    }

    /**
     * How long one import batch may take. A batch of rows, each looked up and numbered as a case in
     * turn, takes the bot far longer than the few seconds an ordinary call is given. Through the
     * gateway its 30 second proxy timeout answers first; this is the bound on a direct connection.
     */
    public static final int IMPORT_TIMEOUT_MS = 120_000;

    /**
     * {@code POST punishments/import}, sent once with {@link #IMPORT_TIMEOUT_MS}.
     *
     * <p>Not retried: a batch that timed out on this side is usually still being written on the
     * bot's, and sending it again would run the two side by side. The import is safe to run again
     * as a whole, so a failed batch ends the run and the next run picks up where it stopped.
     */
    public CompletableFuture<JsonObject> importPunishments(JsonObject body) {
        return async(() -> {
            ApiSettings current = settings;
            ApiSettings once = current.toBuilder().retries(1).build();
            RawResponse response = requests.execute(once,
                    HttpCall.post(guildPath(current, "punishments/import"),
                            body == null ? "{}" : body.toString(), IMPORT_TIMEOUT_MS));
            return Envelopes.unwrapObject(response.status(), response.body());
        });
    }

    /**
     * {@code POST punishments/import/report}: where an import run stands, for the dashboard's
     * import card. A bot older than the route refuses it (404, or 403 where the guild token's scope
     * does not list it yet), which the caller treats as "nobody is listening" rather than as a
     * failed import.
     */
    public CompletableFuture<JsonObject> reportPunishmentImport(Payload body) {
        return reportPunishmentImport(payloadObject(body));
    }

    public CompletableFuture<JsonObject> reportPunishmentImport(JsonObject body) {
        return async(() -> {
            ApiSettings current = settings;
            RawResponse response = requests.execute(current,
                    HttpCall.post(guildPath(current, "punishments/import/report"),
                            body == null ? "{}" : body.toString(), current.timeoutMs()));
            return Envelopes.unwrapObject(response.status(), response.body());
        });
    }

    public CompletableFuture<RawResponse> punishmentSync(String etag) {
        return async(() -> {
            ApiSettings current = settings;
            HttpCall call = HttpCall.get(guildPath(current, "punishments/sync"),
                    current.whitelistSyncTimeoutMs());
            if (Strings.isNotBlank(etag)) {
                call = call.withHeader("If-None-Match", etag);
            }
            return requests.execute(current, call);
        });
    }

    /**
     * {@code GET whitelist/sync} — the full whitelist, or a 304 saying it has not changed.
     *
     * @param etag the ETag from the previous successful fetch, or {@code null} to force a full dump.
     *     Pass {@link WhitelistSyncResult#etag()} straight back; quoting is handled by the bot,
     *     which compares after stripping quotes.
     */
    public CompletableFuture<WhitelistSyncResult> whitelistSync(String etag) {
        return async(() -> {
            ApiSettings current = settings;
            HttpCall call = HttpCall.get(
                    guildPath(current, "whitelist/sync"), current.whitelistSyncTimeoutMs());
            if (Strings.isNotBlank(etag)) {
                call = call.withHeader("If-None-Match", etag);
            }
            return ApiResponses.whitelistSync(requests.execute(current, call));
        });
    }

    /**
     * {@code POST …/servers/{serverId}/config/import} — hand the dashboard a v2 config, once.
     *
     * <p>The only route under {@code servers/} a guild-scoped Minecraft token may call; every other
     * one there is the dashboard's. It is <strong>write-once</strong>, so calling it against a
     * server that already has a document answers {@code 200} with {@code imported: false} and
     * changes nothing — which is what makes it safe to call unconditionally from the first-boot
     * migration without asking permission first.
     *
     * <p>There is deliberately no {@code 404} for an unregistered server: the document is simply
     * inert until a registry row points at it, which is exactly the state a server that has migrated
     * but not yet run {@code /hd setup} is in.
     *
     * @param serverId the server the settings belong to — this server's own id
     * @param modules the {@code modules} document, in the same shape a {@code config.push} carries
     */
    public CompletableFuture<ConfigImportResult> importConfig(String serverId, Payload modules) {
        if (Strings.isBlank(serverId)) {
            throw new IllegalArgumentException("a serverId is required to import config for");
        }
        final Payload document = modules == null ? Payload.empty() : modules;
        final String id = serverId.trim();
        return async(() -> {
            ApiSettings current = settings;
            JsonObject body = new JsonObject();
            body.add("modules", JsonParser.parseString(document.toJson()));
            return ApiResponses.configImport(requests.execute(current,
                    HttpCall.post(guildPath(current, "servers/" + id + "/config/import"),
                            body.toString(), current.timeoutMs())));
        });
    }

    /** {@code GET plugin/latest} — the newest published release, for the update check. */
    public CompletableFuture<PluginRelease> latestRelease() {
        return latestRelease(false);
    }

    /**
     * {@code GET plugin/latest}, with {@code ?fresh=1} when an operator asked by hand.
     *
     * <p>The flag asks the bot to skip its release cache. It travels in the query because the
     * signature covers the path including the query, so it cannot be added or stripped in transit;
     * a bot that predates it ignores it and serves its cache, which is the old behaviour.
     */
    public CompletableFuture<PluginRelease> latestRelease(final boolean fresh) {
        return async(() -> {
            ApiSettings current = settings;
            String route = fresh ? "plugin/latest?fresh=1" : "plugin/latest";
            return ApiResponses.pluginRelease(requests.execute(current,
                    HttpCall.get(guildPath(current, route), current.updateCheckTimeoutMs())));
        });
    }

    // ── Internals ────────────────────────────────────────────────────────────

    /**
     * The one place a task is handed to the executor.
     *
     * <p>{@code supplyAsync(Supplier, Executor)} — the two-argument overload — every time. The
     * one-argument one silently uses the common pool, and the conformance suite fails the build if
     * it appears anywhere under {@code com.heimdall}.
     */
    private <T> CompletableFuture<T> async(Supplier<T> work) {
        return CompletableFuture.supplyAsync(work, executor);
    }

    private static String guildPath(ApiSettings settings, String suffix) {
        return "/api/guilds/" + settings.guildId() + "/minecraft/" + suffix;
    }

    /**
     * Merges Bedrock identity into a request body, if the joining player has one.
     *
     * <p>A no-op for Java players and for servers without Floodgate, in which case the bot falls
     * back to inferring Bedrock from the synthetic UUID and stripping its configured prefix.
     */
    private void addBedrockIdentity(JsonObject body, String uuid) {
        BedrockIdentity identity;
        try {
            identity = bedrockIdentity.resolve(uuid);
        } catch (RuntimeException e) {
            // A misbehaving identity provider must not cost a player their login.
            logger.warn("Bedrock identity lookup failed for " + uuid + ": " + e);
            return;
        }
        if (identity == null || Strings.isBlank(identity.gamertag())) {
            return;
        }
        body.addProperty("isBedrock", Boolean.TRUE);
        body.addProperty("bedrockGamertag", identity.gamertag());
        addIfPresent(body, "bedrockXuid", identity.xuid());
    }

    private static JsonObject payloadObject(Payload payload) {
        if (payload == null || payload.isEmpty()) {
            return new JsonObject();
        }
        JsonElement parsed = JsonParser.parseString(payload.toJson());
        return parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
    }

    private static String encodeQuery(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String encodePath(String value) {
        return encodeQuery(value).replace("+", "%20");
    }

    private static void addIfPresent(JsonObject body, String key, String value) {
        if (Strings.isNotBlank(value)) {
            body.addProperty(key, value);
        }
    }
}
