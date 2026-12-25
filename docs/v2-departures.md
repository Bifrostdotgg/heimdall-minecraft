# Where v3 deliberately differs from v2

The v3 rewrite ports v2's *semantics*, not its structure. Most of what v2 did was right and is
reproduced exactly — the max-extension ceiling, the connection-attempt action derivation, the retry
budget, the envelope tolerance. This file records the places where v3 does something **different on
purpose**, so a future phase can tell a deliberate decision from an accident.

**This is the canonical list.** Commit messages explain a change once, at the moment it lands, and
are then very hard to find. If you change v2 behaviour, add a row here in the same commit.

Each entry says what v2 did, what v3 does, and why. "Parity" items — places where v3 keeps
behaviour that looks wrong — are at the bottom, because "we thought about this and left it alone" is
just as easy to lose.

---

## Behaviour

### D1 — `queuePosition` is a nullable `Integer`

**v2:** primitive `int`, defaulting to 0.
**v3:** `Integer`, `null` when the key is absent.

The bot has two pending-approval branches. Staff approval computes a position and sends it;
scheduled auto-whitelist omits the key entirely (`...(queuePosition !== null && { queuePosition })`).
v2 could not tell that apart from "you are position zero", so the scheduled branch showed players a
queue position that did not exist. `stub-bot`'s ScheduledSam fixture exists for this case.

### D2 — `roleSync` is a tri-state, not a boolean

**v2:** `roleSyncEnabled` boolean plus two nullable lists.
**v3:** `RoleSyncDirective` with `absent()` / `disabled()` / `enabled(target, managed)`.

Three shapes arrive on the wire and they mean three different things: no object at all (no snapshot
yet — change nothing), `{enabled: false}` (the bot is driving LuckPerms over RCON — explicitly keep
out), and the full object. Collapsing the first two into one "not enabled" boolean is how a plugin
ends up fighting the bot over a group.

### D3 — 4xx responses are not retried

**v2:** every failure was retried `retries` times.
**v3:** only 5xx, 408 and 429. Everything else in the 4xx range fails immediately.

A `400 MISSING_FIELDS` is a statement about the request; it will say the same thing in a second's
time. v2 spent three signed round trips learning that, three times per login attempt.

### D4 — `alreadyLinked` is data, not an exception

**v2:** `parseLinkCodeResponse` threw a `RuntimeException` carrying the "already linked to …"
sentence.
**v3:** `LinkCodeResult.alreadyLinked()` is `true` and the Discord fields are populated.

Throwing turned an ordinary, expected answer into an error, discarded the structured fields, and
left the command handler string-matching an exception message to tell it apart from a real failure.

### D5 — `success: false` is an error whatever the status said

**v2:** the envelope's `success` flag was ignored; only the HTTP status decided.
**v3:** a body carrying `success: false` raises `ApiError` even on a 200.

Cheap, and it turns a would-be null-shaped result into a loud failure.

### D6 — `revoked` is exposed on the result

**v2:** parsed and discarded.
**v3:** `ConnectionAttemptResult.revoked()`.

Same `DENY` action either way, but "you were whitelisted and no longer are" deserves a different
message from "you never were", and the bot already sends the flag.

### D7 — v2's 30-second response cache is not ported

**v2:** `ApiClient` kept whole `WhitelistResponse` objects for 30 seconds and replayed them.
**v3:** `InFlight<K,V>` collapses *concurrent* callers onto one outstanding request and retains
nothing once it completes.

The cache replayed stale `roleSync` blocks to later joins, reverting groups that had just changed —
the 2.4.0 outage. A caller arriving one millisecond after a request finishes now makes a fresh one,
so there is no window in which a stale answer exists to be served.

### D8 — the username is sent verbatim

**v2:** lower-cased on both `connection-attempt` and `request-link-code`.
**v3:** sent exactly as the platform reported it, trimmed.

On `connection-attempt` the difference is invisible — `connection.ts` stores what it is handed and
matches case-insensitively. On `request-link-code` it was a data-quality bug: `link.ts` writes
`minecraftUsername` straight from the request body, so every link silently rewrote `Steve` to
`steve` in the bot's database, and the dashboard displayed it that way from then on. Normalising one
endpoint and not the other is exactly how that went unnoticed, so neither is normalised.

### D9 — Bedrock identity is injected, not resolved statically

**v2:** `ApiClient` called `FloodgateSupport.resolve(uuid)`, a static reflective helper, from core.
**v3:** an injectable `BedrockIdentityProvider` interface in core; the Floodgate reflection lives in
a platform module.

Reflection is invisible to the ArchUnit conformance rules, so confining it to a platform module is
the only way "core is platform-free" stays a checkable claim rather than a habit.

### D10 — mirror saves are debounced and atomic

**v2:** `WhitelistCache.saveCache()` serialised the entire file synchronously from
`isCachedWhitelisted`, `addWhitelistedPlayer`, `extendCacheOnJoin`, `extendCacheOnLeave`,
`reconcileFromSync` and `cleanupExpiredEntries` — several of which run on the login thread — using a
plain `FileWriter`.
**v3:** mutations mark the store dirty; the write is coalesced onto the scheduler and goes through
`AtomicFiles` (temp file, then rename), with a synchronous flush on close.

Every join and every leave rewrote the whole whitelist inline, and a pre-warm sync did it once per
player. The plain `FileWriter` also meant a crash mid-write left a truncated file that failed to
parse on the next boot.

### D11 — the mirror owns the sync ETag

**v2:** the ETag was not persisted; a restart pulled a full dump it already had.
**v3:** `MirrorStore.lastEtag()` is stored alongside the entries.

### D12 — a partial restore discards the ETag

**New in v3** (no v2 equivalent — v2 had no ETag to lose).

If loading the mirror drops an unusable entry, the stored ETag is cleared. The ETag asserts "this
mirror holds exactly what the bot last sent", which a partial restore makes false — and the bot
would keep answering `304` to it, so the missing rows would never come back. One full dump on the
next poll is the price.

### D13 — `MirrorEntry` is immutable and mutations go through `compute`

**v2:** mutable fields, unguarded read-modify-write, single-threaded by assumption.
**v3:** immutable entries published through `ConcurrentHashMap.compute`.

v3 genuinely has two threads on it (login thread extending, scheduler reconciling). It also removes
a torn-`long` hazard: the oldest supported hosts run 32-bit JVMs, where a non-volatile `long` read
may tear, and a torn `cacheExpiry` is a whitelist decision made against a timestamp that never
existed.

### D14 — `lastVerified` never moves backward

**New in v3**, found while writing the concurrency test for D13.

Two verifications in flight can arrive out of order. The older one would lower `lastVerified` while
reconcile's never-shrink rule kept the newer, larger expiry — an entry trusted past its own ceiling,
which is the one thing the #771 bound exists to prevent. `verify()` clamps both. In the
single-threaded case v2 was written for, `now` only increases and both clamps are no-ops, so parity
is unaffected.

### D15 — `touchValue` exists so `record` is not the only way to change a value

**v2:** refreshed a player's username in place on a cache hit, without touching `lastVerified`.
**v3:** `MirrorStore.touchValue(key, value)` does the same.

Without it the only option is `record()`, which advances `lastVerified` — so a revoked player would
renew their #771 ceiling every time they changed their name.

### D16 — per-endpoint retry budgets, and the join slack is back

**v2:** one `getOverallTimeoutMs()`; `WhitelistManager` waited `getOverallTimeoutMs() + 1000`.
**v3:** `overallTimeoutMsFor(perAttemptTimeoutMs)` with `whitelistSyncBudgetMs()` /
`updateCheckBudgetMs()`, plus `JOIN_SLACK_MS` and `joinTimeoutMs()`-style accessors.

Two endpoints deliberately run with a longer per-attempt timeout, so one budget could not cover
them: at the defaults the real worst case is 47 s for `whitelist/sync` and 26 s for `plugin/latest`
against a reported 17 s. Bounding a wait on the wrong one reopens #797 / MC-6 on those endpoints.
The `+ 1000` was silently dropped when v2's call site was left behind in the rewrite; it is doing
real work, because `HttpURLConnection` applies the timeout twice (connect, then read).

### D17 — `bootstrap.yml` holds only what is needed to reach the bot

**v2:** a ~200-line `config.yml` per server.
**v3:** endpoint, credentials, `serverId`, role, debug. Everything else arrives as remote config.

A fleet operator changing one message had to edit it on every box, and support could never be sure
what a given server was running.

### D18 — the debug toggle is a field, not a config read

**v2:** `config.getBoolean("logging.debug", false)` on **every** debug call, which on Bukkit
re-reads the backing configuration section.
**v3:** a volatile boolean on the logger, plus a `Supplier<String>` overload so an unread message is
never built.

Dozens of config reads per login, on the login thread.

### D19 — unknown `bootstrap.yml` keys survive in any call order

**New in v3.**

`save()` re-reads the file's unknown keys itself rather than remembering them from a `load()`, so a
caller that saves without loading first cannot silently delete a newer version's settings. The tell
would otherwise be a config file that quietly lost a field on downgrade.

### D24 — socket callbacks carry a generation, and stale ones are inert

**New in v3.**

Every connection attempt gets a monotonic id; a socket's listener captures it and ignores any
callback that arrives once it no longer matches.

v2 had two bugs this closes. A late `onClose` from a socket aborted minutes earlier would schedule a
reconnect that killed the *healthy* socket which had replaced it. And `disconnect()` — a deliberate,
graceful close — fires `onClose` too, which looked exactly like an unexpected drop, so the client
immediately reconnected itself; v2 papered over that by destroying its scheduler, which is why its
reconnect path had "no live scheduler" branches to rebuild one.

### D25 — any inbound frame refreshes liveness, not just pings and pongs

**v2:** `lastPong` moved only for a `ping` or a `pong`.
**v3:** every parseable inbound frame moves it.

A link that is delivering role syncs is demonstrably alive. Under v2's narrower rule a busy
connection could still be aborted by its own heartbeat because the bot happened to be too busy to
run its ping sweep — the client tearing down a connection that was working, on the evidence of a
timer rather than of the link.

### D26 — the tunnel has its own scheduler, and does not own it

**v2:** created and destroyed a private `heimdall-ws` scheduler inside the WebSocket client, on
every connect and every disconnect.
**v3:** `HeimdallExecutors` owns a `heimdall-ws` single-thread scheduler alongside `heimdall-io` and
`heimdall-sched`; the tunnel borrows it and never shuts it down.

Two separate points. *Owning* it was what forced v2's teardown paths to reconstruct one, and what
made "disconnect" and "shut down" hard to tell apart. *Separating* it from `heimdall-sched` is the
new part: both are single-threaded, so sharing would queue the heartbeat behind whatever periodic
work was running — and a whitelist poll that blocks for its full retry budget is tens of seconds. A
heartbeat tick that late is indistinguishable, to its own timeout check and to the bot's sweep, from
a dead link, so the tunnel would abort a healthy socket because a poll was slow.

### D27 — message handlers never run on the socket's reading thread

**v2:** a single `BiConsumer` message handler, invoked inline from the read callback.
**v3:** a subscription registry; every handler runs on `heimdall-io` or on an executor it named.

v2's role-sync handler made an HTTP call from that callback, so the socket stopped reading for the
length of a round trip — and the heartbeat check, seeing no traffic, aborted a connection that was
working perfectly. The consequence to know when writing one: handlers no longer run in wire order
relative to each other.

### D28 — the reconnect delay is atomic

**v2:** a plain `long`, written by whichever thread noticed the failure and read by another.
**v3:** an `AtomicLong` inside `ReconnectPolicy`.

The oldest supported hosts run 32-bit JVMs, where a non-volatile `long` read may tear. A torn
backoff delay is a reconnect scheduled for a duration nobody chose.

### D29 — remote-config version monotonicity is scoped to a connection

**New in v3.**

A `config.push` older than the one in force is ignored (and still acknowledged, so the bot does not
re-send it forever). But the floor **resets** when a connection negotiates v3, so the first push of
a session is always applied.

An absolute floor wedges. The disk cache outlives the bot's own counter: a guild document recreated
bot-side starts counting from 1 again, and a plugin holding a cached version 7 would then reject
every push it ever received and run on stale config permanently — fixable only by deleting a file on
the server. The bot is the source of truth and has just stated its version in `identify_ack`, so the
ordering guarantee is applied where the ordering hazard actually is: within one connection, where
fire-and-forget frames really can arrive replayed or out of order.

Two details of that rule are worth stating, because both are visible to an operator reading logs:

- **Within a session, an *equal* version is dropped as firmly as an older one**, even when it
  carries different content. The bot's counter is the authority on whether anything changed, and a
  re-push at an unchanged version is what a reconnect produces rather than what an edit produces.
- **A version that goes *backwards* across a reconnect is applied, and logs a warning.** That is the
  floor reset doing exactly what it exists for — a guild document recreated bot-side — but it is
  also the only situation in which the reset does something surprising, and nothing else in the
  plugin's logs would hint at the cause. A repeat of that line points upstream, at the bot.

### D30 — modules do not have to clean up after themselves

**v2:** no disable path at all. A feature was "off" because its own code checked a boolean on every
call; its listeners stayed registered for the life of the server.
**v3:** every registry a module can reach is reached through its `ModuleContext`, which records what
it registered, so `ModuleManager.disable(id)` unwinds all of it without knowing what any of it was.

Trusting each module's `disable()` fails the first time somebody adds a listener and forgets, and
the symptom — a disabled module still gating logins — is one nobody attributes to the module that
was turned off weeks ago. A module that throws on the way *out* still has its registrations unwound,
which is the case that justifies the whole mechanism.

### D31 — a module that fails to start is contained, and not retried

**New in v3** (v2 had nothing to fail).

`enable()` throwing unwinds the module's partial registrations, marks it `FAILED`, and leaves the
rest of the plugin running. It is not retried while it stays in the desired set: it will fail again
for the same reason, and retrying on every config push turns one severe line into a flood that
buries the cause. Toggling it off and on in the dashboard clears the state — which is what an
operator does after fixing the problem anyway.

### D32 — abstain is a third answer, not a synonym for allow

**New in v3** (v2 had no pipeline; each check was a hardcoded step in one method).

A login or chat interceptor returns allow, deny, or abstain. Collapsing abstain into allow means the
first indifferent check — a module that is switched off, a bypassed player, a check that does not
apply on this platform — silently vetoes every stricter check behind it, with nothing in any log to
say so. An interceptor that throws is treated as having abstained: a broken check must neither lock
a server's whole player base out nor wave them all through.

### D33 — remote-config module entries are accepted flat *and* nested

**New in v3.**

The v3 design specifies `{"enabled": true, "settings": {...}}`. `stub-bot` — the executable copy of
the bot's wire contract — sends settings flat alongside `enabled`:
`{"enabled": true, "mode": "websocket"}`. Both are read.

A parser that only understood the nested form would read every flat entry as having no settings, and
a module would silently run on its defaults while the dashboard showed the operator a value it had
definitely saved. Declaring one shape correct and letting the other fail silently is the worst
available outcome, so neither is.


### D38 — an inbound error abandons the connection, and always aborts the socket

**v2:** used `java.net.http.WebSocket`, whose `onError` is terminal.
**v3:** uses nv-websocket-client, whose `onError` is **not**.

nv fires `onError` immediately before every specific error callback, including recoverable ones —
verified against the 2.14 bytecode: `WritingThread` calls `callOnError` and then `callOnSendError`
for a failed frame write. The terminal callback is `onDisconnected`. So a failed write arrives as an
error on a socket that is still wide open, with its reading and writing threads alive.

Every lost-connection path therefore aborts the socket, not just the ones where it is presumed dead.
That makes the fatal/non-fatal distinction stop mattering: a recoverable error becomes one clean
reconnect instead of an orphaned live socket, two leaked threads and a duplicate connection opened
beside it. Treating a possibly-recoverable error as connection-abandoning is the deliberate side of
the trade — one reconnect is cheap, a half-dead socket that keeps failing sends is not.

### D39 — a login interceptor declares what its own failure means

**v2:** the login path caught its API exception inline and consulted the configured fallback mode
there.
**v3:** `Interceptor.failureVerdict(cause)`, defaulting to abstain, applied by the pipeline when a
check throws.

The default is v2's effective behaviour at this level — fail open — but stated rather than implied,
and the severe log line now names the module rather than a priority number. Defaulting to deny was
rejected: it would turn any bug in any interceptor into a server nobody can join, which is a worse
outage than the one it would guard against.

**This is a backstop, not the mechanism.** "The bot is unreachable — admit or refuse?" is a policy a
server owner configures and it belongs *inside* the interceptor, which is the only thing that knows
a request failed rather than that something unexpected happened. The whitelist module in 1d must
implement its fallback mode there, exactly as v2's catch did. A module using `failureVerdict` for
its offline policy has put the policy in the wrong place.

### D40 — numbers are compared by value, not by Gson's rules

**New in v3**, and a correction to v3's own first attempt.

Gson's `JsonPrimitive.equals` is not transitive across the parser and the builder: it compares two
numbers as integers only when both are `Long`/`Integer`/`Short`/`Byte`/`BigInteger`, and the parser
produces a `LazilyParsedNumber`, which falls to the `double` branch. So a parsed
`1234567890123456789` equalled a built `1234567890123456789` *and* a built `1234567890123456788`,
while those two were not equal to each other. Near 1.2e18 the gap between representable doubles is
256, and snowflakes minted seconds apart differ by less.

`Payload` now compares and hashes through one `BigDecimal` normalisation, which keeps 64-bit ids
exact, treats `1` and `1.0` as one number, and folds `-0.0` into `0.0`. It matters because
`RemoteConfig` fires a module's change listeners based on value equality, so a setting carrying a
snowflake would silently stop reporting changes.

Related, same class: `optInt` range-checks before narrowing. `getAsInt()` on a parsed number is a
cast that never complains, so `5000000000` came back as `705032704` — under the exact method
departure D1's nullable `queuePosition` depends on. And the boolean accessors are type-strict; Gson
would answer `false` for the string `"yes"`, which is a confident wrong answer about whether a
module is enabled.

### D41 — a correlated request's timeout is cancelled when its reply arrives

**v2:** scheduled a timeout per request and never cancelled it; every one sat on the scheduler until
its full deadline elapsed, however quickly the request had been answered.
**v3:** the handle is kept and cancelled on reply, on abandon, and on teardown.

With `setRemoveOnCancelPolicy` set on the pool, cancelling drops the task from the queue
immediately. Under a burst of fast requests that is the difference between a queue that drains and
one that grows for the length of the longest timeout.


### D42 — the platform string is honest, with the old value kept beside it

**v2:** the Bukkit entry point sent `platform: "paper"` unconditionally.
**v3:** sends what the server reports (`paper`, `spigot`, `craftbukkit`, `purpur`, …) and adds
`platformFamily`, carrying exactly the value v2's `platform` did.

A good share of the fleet is not Paper, and support had a dashboard saying "Paper" for a server
whose problem was that it was not Paper. Collapsing the two into one field would mean choosing
between breaking whatever bot-side code matches on the old spelling and lying to it, so both are
sent. On Velocity the two readings agree and `platformFamily` is `velocity`.

`serverName` is also no longer sent from the Bukkit side at all: `Bukkit.getServerName()` is
deprecated and has been removed outright on modern Paper, so calling it would be a
`NoSuchMethodError` on the servers most of the fleet runs. The handshake already falls back to the
`serverId` from `bootstrap.yml`, which is the name the operator chose anyway.

### D43 — chat uses the deprecated event, on every version

**v2:** Paper-only, and used `AsyncPlayerChatEvent`.
**v3:** the same event, and deliberately *not* Paper's `AsyncChatEvent`, despite compiling against
a Paper API that has it.

This is a shading constraint, not a preference. `AsyncChatEvent.message()` returns a
`net.kyori.adventure.text.Component` supplied by the **server**, while Heimdall shades its own
Adventure and `:app` relocates it into `com.heimdall.libs.kyori`. Shadow rewrites every `net.kyori`
reference in every class it merges — including that call's method descriptor — so the compiled call
would ask a server-supplied event for a relocated type and fail with `NoSuchMethodError` on exactly
the modern Paper servers the modern event was added for.

Un-relocating Adventure is not available as a fix: `adventure-platform-bukkit` pins the
`adventure-api` version it needs, and on Paper the server's own copy would win the parent-first
lookup at whatever version that Paper line carries. Relocation cannot be excluded for one consumer.
`AsyncPlayerChatEvent` is a plain `String`, fires from 1.8.8 to current, and has none of that
problem. Deprecated is not the same as absent.

**Two residual risks, neither of them closed.** They are written down here rather than in a comment
because the day either one bites, this is the file somebody will search.

1. *Deprecated-for-removal is a countdown.* Paper has marked `AsyncPlayerChatEvent` for removal, and
   the choice above is a bet that it outlives the shading constraint. If Paper drops it first, the
   options are a reflective `AsyncChatEvent` bridge that never names a `net.kyori` type (the
   `VelocityText` technique in D44, applied to a Bukkit event), or un-relocating Adventure and
   pinning a version that satisfies `adventure-platform-bukkit` on every supported Paper — which is
   the harder problem, not the easier one.
2. *Cancellation of signed chat is asserted, not verified.* Since 1.19 a client signs its messages,
   and cancelling a chat event on a modern Paper is believed to suppress the message without
   producing a client-side "chat validation failure" disconnect. Nothing in this repo has
   demonstrated that: the smoke matrix boots servers, it does not join them, so no chat has ever
   been cancelled on 1.21 by any test.

TODO(**1f**, moved from 1d and then from 1e): a headless-client join on the `paper-1.21.8` row —
connect, send a message, assert it is suppressed and that the client stays connected. That single
test settles risk 2 and turns the chat interceptor from a design into a behaviour.

1d added `smoke/connected.sh`, which boots a server against a real bot and asserts the whole wire, but
it still never joins a player: there is no headless client in the harness. What 1d *did* do is build
the container topology a headless client would plug into, so the remaining work is the client itself
rather than the scenario around it.

**1e narrowed the gap without closing it.** `/hd test <player>` drives the real login interceptor for
a named player and the smoke matrix asserts both a deny (corroborated by the stub) and an allow from
the pre-warmed mirror — so the login *decision* is now exercised end to end on a real server. What is
still unexercised is everything downstream of the decision: the platform's own login listener, the
kick screen, and chat cancellation. All three need a client to be connected, and none of them is
reachable from a console command.

### D44 — Velocity's text boundary is crossed reflectively

**v2:** no shading, so Velocity's `Component` was simply *the* `Component`.
**v3:** four calls — build a component, build a denial result, send a message, disconnect a player —
go through reflection in `VelocityText`, and nothing else on Velocity does.

Same root cause as D43, arriving somewhere it cannot be avoided: Velocity's API takes a `Component`
on every method that shows a player anything, and there is no String-shaped alternative. The class
names are assembled from an array of fragments rather than written as literals, because Shadow's
remapper rewrites string constants that match a relocation pattern and javac folds
`"net.kyori" + ".adventure"` into one constant before Shadow ever sees it.

If the bridge cannot resolve, a denied login is **still denied** — with Velocity's default message
instead of Heimdall's. Refusing without an explanation is bad; admitting somebody because a text
library did not load would be a security hole.

### D45 — the console tap is rebuilt for the versions it actually runs on

**v2:** `ConsoleStreamer` attached a Log4j appender using the five-argument `AbstractAppender`
constructor, stamped lines with `LogEvent.getTimeMillis()`, stripped ANSI with a pattern that had
lost its leading `ESC`, and fanned out on the logging thread.
**v3:** the four-argument constructor, `System.currentTimeMillis()` at capture, a corrected pattern,
and fan-out on `heimdall-io` behind a bounded queue and a re-entrancy guard.

Every one of those is a version or a correctness problem v2 did not have to face because it targeted
modern Paper only:

- the five-argument constructor arrived in Log4j **2.11.2**; Minecraft 1.8.8 ships **2.0-beta9**, so
  on the oldest supported server v2's code is a `NoSuchMethodError` the moment console streaming is
  switched on. The four-argument form is deprecated on modern Log4j and present in every 2.x, which
  is the only property that matters when the runtime version spans a decade;
- `getTimeMillis()` arrived in 2.4 — beta9 has only `getMillis()`. Stamping at capture is the same
  instant to within the time it takes Log4j to call an appender, and needs no reflection;
- v2's ANSI pattern began at the `[`, so it also ate ordinary bracketed text: `[12:00:00 INFO]` lost
  its closing bracket on the way to Discord;
- delivering to consumers on the logging thread puts a plugin's callback on the critical path of
  every line the server writes.

The appender is attached **eagerly at enable**, not lazily when the console module first asks, so
the boot-smoke matrix exercises the attach on all eight supported servers on every run —
including the two BungeeCord rows, which exercise a different implementation entirely (D77)
behind the same one-line assertion.

### D46 — one LuckPerms implementation, with both platforms' fixes

**v2:** two implementations that had drifted. The Velocity one re-resolved the API lazily, checked a
group existed before granting it, and awaited the save; the Bukkit one did none of those.
**v3:** one implementation in `:platform-common`, with all three behaviours.

`net.luckperms:api` is platform-neutral — the same artifact on Bukkit and on Velocity — so there was
never a reason for two files, only an opportunity for them to disagree. The Bukkit copy's
constructor-time resolve is issue #796 / MC-10: with no load-order guarantee between plugins, a
server where LuckPerms started second had role sync dead for the whole process. Not awaiting
`saveUser` meant a server stopped in the seconds after a sync lost it.

The group diff is extracted into `GroupDiff` as a pure function of three lists, because that is the
part that fails quietly. An empty managed list means **change nothing**, never "manage everything" —
reading it the other way would strip every group on the server on the first sync after a deploy.

### D47 — the admin command is `/hd`, and `/hdp` on the proxy

**v2:** `/hwl` on both.
**v3:** `/hd` on the Bukkit family, `/hdp` on Velocity.

In a proxied network both are installed, and a player typing one name reaches whichever component
claimed it first — which is always the proxy, because it intercepts before forwarding. v2 therefore
had a command whose meaning depended on where the player was standing. Two verbs mean "am I asking
the gatekeeper or this backend?" is answered by what you typed.

**Each has a spelled-out alias, and the pair is chosen for the same reason.** `/hd` also answers to
`/heimdall`, and `/hdp` to `/heimdallproxy`. The abbreviations are what anyone will actually type
once they know which is which; the long forms exist for the moment before that, and they cannot
collide with each other any more than the short ones can. There is deliberately **no bare
`/heimdall` on the proxy** — it is the one name an operator would expect to work on both, and a
name that resolves to whichever component claimed it first is precisely the v2 problem this
departure exists to close.

The module commands added in 1d follow the same rule from the other direction: `/linkdiscord`,
`/link` and `/offend` are registered **identically on both platforms**, because unlike the admin
command they mean the same thing wherever they are typed. A player linking their account does not
care whether the proxy or the backend answered.

**`/hwl` still answers, on both platforms, and says so once (1e).** Every v2 install's operators,
runbooks and staff macros say `/hwl`, and v2 registered it on the proxy as well as on the backend, so
removing it outright would make "Unknown command" the first thing a migrating server says to the
person who just upgraded it. It is registered on both, forwards to the same tree, and tells the
sender the name changed **once per server start** — not once per use, which is a notice people learn
to scroll past. It is excluded from the help listing, because help is for what to type next rather
than for what used to work.

It is a real command rather than an alias of `/hd`, and on the Bukkit family it has to be: aliases
are fixed in `plugin.yml` at load time and the plugin has to be able to tell the two names apart in
order to warn about one of them.

### D52 — session handlers run off the event thread, and carry their own timestamp

**New in 1d**, and the two parts of S1 that were left to the implementation.

`PlayerSessionEvents.join(handle, timestampMs)` hands off to `heimdall-io` and returns. On Bukkit,
`PlayerJoinEvent` is on the main server thread, so a listener that wrote a mirror entry — let alone
one that made a network call — would put that on the tick loop for every join. What actually runs
there is building a handle and queueing a task.

Two consequences, both deliberate:

- **join and quit are no longer ordered relative to each other.** A quit for somebody who
  reconnected immediately can in principle be delivered after the second join. This is the same
  trade departure D27 made for tunnel handlers, for the same reason, and it is why the timestamp is
  stamped on the event thread and carried rather than read by the listener — "now" at delivery is an
  unknown distance after the thing that happened.
- **A rejected hand-off is dropped with a debug line.** That only happens while the pools are
  shutting down, which is the one moment a missed cache extension costs nothing, and throwing would
  put a plugin fault in the server log for something the plugin was already stopping for.

Bukkit uses `PlayerJoinEvent` / `PlayerQuitEvent` at `MONITOR`. Velocity uses `PostLoginEvent`
rather than `LoginEvent` (the latter can still refuse the connection, so a join reported from it is
sometimes a join that never happened) and `DisconnectEvent` rather than `ServerDisconnectEvent` (a
player moving between backends has not left the network, and treating a `/server` as a quit would
slide a cache window on every one).

### D53 — a command is a registration, not a branch in the entry point

**v2:** every command was an `if (commandName.equalsIgnoreCase(...))` inside a 1,086-line
`JavaPlugin`, and there was no way to unregister one. A feature that was "off" still answered.
**v3:** `CommandRegistrar` is the fifth focused interface behind `PlatformFacade`; a module builds a
`CommandSpec` and hands it to `ModuleContext.registerCommand`, and the handle is unwound with
everything else when the module is disabled (departure D30 applied to commands).

The platforms differ in one visible way, and it is worth stating rather than smoothing over.
**Velocity really unregisters**; Bukkit cannot. A Bukkit command's existence and its aliases are
fixed at load time by `plugin.yml`, so disabling a module puts its executor back to the plugin's own
— the verb still exists and prints its usage line, but it no longer reaches the module. The command
map can be reached reflectively; v2 did not, and neither does v3. That map's shape has changed
across the decade of servers this jar supports, the reflective path is invisible to the conformance
rules, and the failure mode is a verb that silently does not exist on one server generation.

The same asymmetry is why `CommandSpec.aliases()` is documented as *advertised* rather than
guaranteed, and why `BukkitCommandRegistrar` warns when a spec names an alias the descriptor does
not. A silent difference between the two platforms is exactly how "it works on my proxy" is born.

### D54 — the guild is discovered from the token, never configured

**v2:** `api.guildId` in `config.yml`, filled in by hand.
**v3:** no guild field to configure at all. On start with credentials, `HeimdallRuntime` calls
`POST /api/minecraft/identify` (HMAC-signed, with an optional `X-Token-Id` header) and uses what the
bot answers.

v2's field was the single most common support problem, and its failure mode is the worst available:
a snowflake copied from the wrong server, or out of a message link, signs perfectly and is refused —
or, worse, succeeds against a guild the operator does not own. The token already encodes the answer,
so the token is asked.

Three details follow from it:

- **"Discovering" is a first-class state, beside "not set up".** While `GuildDiscovery` is retrying,
  commands answer and modules run; the one thing missing is the tunnel, whose URL is keyed by guild.
  The state is logged once at start, and the retry backs off from 5 s to 5 minutes and never gives
  up — a bot that is down for an hour must not leave a server unable to connect without a restart.
  The first failure is a warning and every one after it is debug, so an hour of downtime does not
  bury the rest of the log.
- **`bootstrap.yml` gains a `guildId` key, and it is a cache.** It is written by the plugin, never
  asked for by the setup flow, and overwritten by whatever `identify` next answers. It exists so a
  restart *during* a bot outage can still dial the tunnel it dialled yesterday instead of sitting in
  the discovering state until the bot returns. Persisting is best-effort: a read-only data directory
  costs one `identify` per boot, which is much better than refusing to connect.
- **A blank `guildId` in the response is an error, not an empty string.** Everything downstream
  builds a path out of it, so an empty guild yields `/api/guilds//minecraft/…` — a 404 on every
  endpoint, from a client that believes it is fully configured.

### D60 — an unresolved guild runs the fallback mode; it is not an automatic refusal

**v2:** the login listener checked its guild id and, if it was empty, disallowed with the
`apiUnavailable` message — unconditionally, whatever `advanced.apiFallbackMode` said.
**v3:** the same state runs the configured fallback, exactly as an unreachable bot does.

Security-relevant in both directions, so the reasoning matters more than the change.

v2 could afford to refuse, because its guild id came out of a config file: an empty one meant a
misconfigured server, which is a permanent state an operator has to fix, and refusing everybody is a
reasonable way to make them fix it. In v3 the guild is *discovered* (D54), so "unresolved" is a
transient state every server passes through on the way up — and one a restart during a bot outage
can leave a perfectly healthy server sitting in for minutes. Refusing there would mean a bot
redeploy locks out a server whose mirror holds the entire whitelist, which is exactly the outage the
pre-warm design exists to prevent, reintroduced at a different door.

So the state is treated as what it is: the bot cannot be consulted. `apiFallbackMode` decides, and
its default (`whitelist-only`) serves the mirror. The security properties are then the ones the
operator chose rather than ones this branch imposed:

- a genuinely fresh server has an empty mirror, so `whitelist-only` refuses everybody anyway — v2's
  outcome, reached by policy rather than by special case;
- an operator who wants v2's behaviour exactly sets `deny`, and gets it;
- `allow` admits everybody, which is what `allow` means and what that operator asked for.

The one thing this must not do is *report* while unresolved. A mirror hit fires a background
connection-attempt, and with no guild that builds `/api/guilds//minecraft/connection-attempt` — a
malformed, signed, 404'd request per returning player. The check sits before the report rather than
after it, and is tested.

### D55 — the declared capability set is what the build CAN run, not what is running

**New in 1d**, and a correction to v3's own first attempt.

`ModuleManager.capabilities()` was the union over **enabled** modules, on the reasoning that
claiming one for a switched-off module means receiving settings nothing reads. That reasoning is
right about the cost and wrong about the alternative, and the alternative is a deadlock:

- the bot narrows its `config.push` to the base ids of the capabilities the client declared;
- a module is enabled only because a push said it should be;
- so a server with no config cache has nothing enabled, declares nothing, receives no config, and
  can never enable anything — and every subsequent boot is in the same state.

It is worse than a missing feature. An **empty `capabilities` array is not a v3 handshake at all**
as far as the bot is concerned (`stub-bot/README.md`: the handshake is triggered by a non-empty
array alone), so the connection silently negotiates down to v2-compat and the plugin runs on its
built-in defaults with no dashboard control whatsoever, while the bot believes it is talking to a v2
plugin and behaves accordingly.

The set is now the union over **registered and eligible** modules, recomputed at registration rather
than only on a lifecycle transition. An `INELIGIBLE` module still declares nothing, and that
exclusion is the one that survives the argument above: it cannot run on this instance whatever the
dashboard says, so config for it really would be settings nothing reads. A `FAILED` one stays
declared — an operator fixing it should not also have to reconnect the tunnel.

**Found by `smoke/connected.sh` on its first run**, which was the first boot in the project's history
with real modules and a real bot in one process. 434 unit tests could not see it: the module tests
had no tunnel, and the tunnel tests had no modules. That is the whole argument for the connected
scenario existing.

### D56 — a module reaches the API through a gateway, not a captured client (RESOLVED in 1e)

**Raised in 1d as a seam that would have to change; 1e changed it.** The original entry is kept
below because the failure it describes is the one somebody will go looking for, and because the
answer 1e chose is not the one it proposed.

**What 1e built.** `ModuleContext.api()` returns a `HeimdallApi` and is **never null**. There is one
per plugin, created before any module is registered, and it wraps the single `ApiClient` core has
always reconfigured in place. Its three states are *derived from the settings* rather than tracked
separately, so they cannot disagree with what the next request would do:

| State | Meaning |
|---|---|
| `NOT_CONFIGURED` | no endpoint or no token. Run `/hd setup`. |
| `DISCOVERING` | credentials, but `identify` has not answered, so there is no guild for a path. |
| `READY` | go. |

In the first two, every endpoint returns an **already-failed** future carrying
`ApiUnavailableException` with the reason on it. Nothing is sent, and that is load-bearing rather
than tidy: without a guild the client would build `/api/guilds//minecraft/connection-attempt`, and a
warm mirror on a restarting server turns that into one signed, malformed, guaranteed-404 request per
returning player. A caller that would rather branch than catch asks `isUsable()` first, which is what
the whitelist interceptor does — "no guild yet" is a reason to run the configured fallback, not a
reason to report an error.

**Neither of the two options the original entry offered was taken.** `Optional` would have put a
branch at every call site and said nothing about *why*; a queue would have made a login wait for a
bot that might never answer. Deriving the state and failing fast is the third answer, and it fell out
of the observation the entry itself makes: guild discovery never had this problem because it
reconfigures one client in place. So everything else was made to work the same way.

**Three bugs, one shape.** The same "captured once, at enable, and never replaced" mistake had three
instances, and all three are closed by making the objects stable rather than by fixing each:

- a module's API client (this entry);
- a module's **tunnel subscriptions**, which went to the offline no-op bus on an unconfigured server
  and were never re-made — so a freshly claimed server received role syncs nothing was listening for.
  The `TunnelClient` is now built on every boot, configured or not, and `applySettings` re-points it;
- **`TunnelSpiService`**, which captured the same absent bus at enable, leaving a third-party
  plugin's SPI dead until a restart. That was the 1c TODO; it needed no re-install, only a tunnel
  that was already there.

`smoke/connected.sh`'s `paper-setup` row is the end-to-end proof: an unclaimed server, a code minted
in the stub, `/hd setup` typed into the console, and a tunnel that comes up and enables modules in
the same boot.

The original entry follows.

`ModuleContext` exposes the tunnel, the pipelines, the scheduler, the mirror factory, the platform
and the settings — but not `ApiClient`. Three of the four feature modules need it, so each takes it
as a constructor argument from the wiring in `HeimdallModules`, and each tolerates `null` (a server
that was never set up) rather than refusing to register.

Nullable constructor arguments in three places is not a good long-term answer, and the reason it is
the 1d answer is scope: exposing the client on `ModuleContext` means deciding what a module sees
when there is no client and when the guild is still being discovered, and that decision is better
made alongside the setup flow in 1e than in passing here. **Prerequisite for 1e:** decide between
`ModuleContext.api()` returning an `Optional`, and a core-owned gateway that queues or fails calls
made before the guild resolves. Do not add a fourth nullable constructor argument first.

*(In the event there were two nullable arguments, not three — the role-sync module never took one —
and neither of the two options above was chosen. See the resolution above.)*

**There is a live consequence, not only an aesthetic one.** Each module captures the reference it was
constructed with, once, at registration — before `start()`, and therefore before anything could have
resolved a guild. On a server that was never set up that reference is `null` forever, so when
`/hd setup` lands in 1e and configures a server *without a restart*, `/offend` and `/linkdiscord`
will still refuse: the modules are holding a null client and nothing re-hands them a live one.

Guild discovery does not have this problem, because it reconfigures the single `ApiClient` instance
in place rather than replacing it — which is the shape the gateway needs. Whatever 1e builds must
make a module's view of the API survive the server being configured underneath it, and the setup
flow is not testable end to end until it does.

### D61 — the admin command tree is one platform-free class, and the platforms only name it

**v2:** a chain of `equalsIgnoreCase` branches inside two entry points of 1,086 and 1,311 lines.
**v3:** `com.heimdall.core.admin`, registered through each platform's own `CommandRegistrar`.

The two halves of v2's tree had drifted and nothing could have noticed. `/hwl cache` on the proxy
never grew the `cleanup` branch the Paper one had; `/hwl test` printed different fields on each; and
neither could be exercised without starting a Minecraft server, so neither ever was. Both are the
same defect: a command tree that lives inside a `JavaPlugin` is a command tree nobody can run a test
against.

Everything in the new package takes a `CommandSource` and returns nothing platform-shaped, so the
whole tree is driven in `AdminCommandTest` with a fake sender. What differs per platform is one
string — `hd` or `hdp` — and one list of aliases.

Two consequences worth stating:

- **Three verbs need a feature module, and core cannot name one.** `test`, `cache` and `offense` go
  through small interfaces (`WhitelistAdmin`, `OffenseAdmin`, `UpdateAdmin`) that the modules
  implement and `HeimdallModules` — the one place that already depends on both sides — introduces.
  Each has a `NONE` implementation, so a build compiled without a module has a verb that says the
  feature is not installed rather than a hole in the tree.
- **Every blocking verb hands off to `heimdall-io` and acknowledges first.** A command handler is on
  the main server thread on the Bukkit family, and half of these make a signed round trip with a
  retry budget behind it — up to 47 seconds for a whitelist sync. The acknowledgement is not
  politeness: silence for that long reads as a command that did not register.

### D62 — a v2 config is migrated on first boot, and its settings stay inert until the server is claimed

**v2:** a ~200-line `config.yml` (Bukkit) or `config.json` (Velocity) per server.
**v3:** found on first boot, translated, and the original kept as `*.v2-backup`.

The credentials become a `bootstrap.yml` in **legacy mode** — v2 had no token id, and the guild key
signs identically on both HTTP and the WebSocket upgrade, so a migrated server connects with exactly
what it had. v2's `api.guildId` is carried across as the *cache* (departure D54), not as a setting:
it is provisional, and `identify` overwrites it.

Three details that are not obvious:

- **The v2 file is next door, not in the new plugin's directory.** v2's plugin is called
  `HeimdallWhitelist` and v3's is called `Heimdall`, so a server whose jar has just been swapped has
  a brand-new empty directory and its entire configuration in the sibling one. A migration that only
  searched its own directory would find nothing on every real upgrade — which is the one case it
  exists for. Both are searched, the new one first, because an operator who moved the file by hand
  meant it.
- **The translated settings are posted to `config/import`, which is write-once, and the document is
  inert until the server is claimed.** The bot never reads a config store for a serverId it has no
  registry row for, so a migrated-but-unclaimed server runs its **built-in defaults** — which are
  v2's shipped values, so nothing changes for its players. The imported settings activate the moment
  `/hd setup` claims it. That is correct and it is surprising, so the migration log line says it in
  as many words: otherwise the operator's experience is "migration succeeded, dashboard shows my
  settings, server ignores them".
- **Nothing is ever deleted, and nothing is renamed until the write succeeds.** A migration that
  could not write `bootstrap.yml` leaves the v2 file exactly where it was, so fixing the permissions
  and restarting retries it. A backup name that is taken gets `.1`, `.2`, and a rename that fails
  is a warning on a migration that has already succeeded.

### D63 — the update check runs immediately, and publishes one snapshot

**v2:** `UpdateChecker` with two independent volatile fields, and a periodic check that first ran
after a full interval.
**v3:** one immutable holder in one volatile field, and the first check runs at start.

The hardening is deliberately **verbatim** — the `github.com`/`githubusercontent.com` allowlist, the
HTTPS-only rule, the 50 MB streaming cap, the `.part` staging and atomic swap, both jar-install
strategies. What changed is two things v2 got wrong in ways that only show under concurrency or on
the first boot:

- v2's `latestRelease` and `updateAvailable` were separate volatiles written one after the other, so
  a reader between the two writes could render "3.0.0 → 3.0.0". They are now one object, assigned
  once, and every multi-fact reader takes a single snapshot into a local.
- v2 scheduled the first check a full interval out, so a server restarted more often than every
  twelve hours never checked at all. The first one is now immediate, which is also when the answer
  is most useful — a server that has just started is the one whose operator is looking at the log.

The download policy is an object rather than a set of constants so the hardening can be tested
against a loopback HTTP fixture, and there is a test asserting that the production policy refuses
both `127.0.0.1` and plain `http://` — so the loosening cannot quietly become the default.

### D64 — `/hd test` runs the real interceptor with its writes suppressed

**v2:** `/hwl test` made a bare `connection-attempt` call and printed four fields from the answer.
**v3:** the whole login path runs, and reports which check decided.

The bot's answer is not the login decision, and the gap between them is where the hard support cases
live: a bypassed UUID never reaches the bot, a backend with `enforceOnBackend` off abstains, a warm
mirror answers during an outage, and the fallback mode decides when nothing else could. v2's test
command was blind to all four.

So the interceptor gained one internal method taking a `commit` flag, and `intercept` is a one-line
wrapper over it. With `commit == false` nothing is written *locally*: no mirror extension, no verified
record, and no background connection report — because an operator asking whether somebody *can* join
must not thereby cache them as somebody who did. The probe also bypasses the in-flight request
collapsing for the same reason: joining a real login's outstanding request would mean its completion
applied a role snapshot on the probe's behalf.

**One thing a probe on a mirror MISS does write, and it is bot-side: a real `connection-attempt`.**
When the mirror does not hold the player, the probe asks the bot exactly as a login would, and the
bot records that as a connection-history / `lastSeen` / join-feed entry against that player — because
to the bot it is indistinguishable from a real attempt. This is v2's behaviour (its `/hwl test` made
the same call) and it is kept for parity, but it is the surprising survivor an operator running
`/hd test <someone>` in a loop must know about: they are writing to that player's history on the
dashboard, once per probe that misses the mirror. A probe that *hits* the mirror never reaches the
bot and writes nothing anywhere.

A reimplementation would have been the obvious alternative and is the wrong one. The states worth
testing are exactly the ones a second implementation would get subtly wrong, and a diagnostic that
disagrees with the thing it is diagnosing is worse than no diagnostic.

**Resolving the name is part of the answer.** Online player first, then the mirror's own
uuid-to-name mapping — which covers anybody on the whitelist, i.e. the case an operator actually has
— and only then vanilla's `OfflinePlayer:<name>` hash. The command prints whichever UUID it used, so
an operator can see for themselves when the answer is about a derived identity. Asking Mojang is
deliberately not a fourth option; the bot holds the mapping, and a fabricated identity is the failure
departure D58 is about.

### D65 — a setup code is never retried

**New in v3** (v2 had no setup flow).

Every other request in the plugin retries on a transport failure. The claim does not:
`ClaimClient` pins `retries` to 1. A setup code is single-use and the bot consumes it atomically, so
a retry after a response the client failed to read presents a code the bot has already spent — and
the operator is told their code is invalid while the credentials it bought are lost bot-side, with
no way to ask for them again.

Failing the first attempt and saying so is the honest outcome. The bot's own rate limit makes the
same point from the other end: ten failures and it answers `429` to everything, valid codes
included, which is worth knowing before somebody burns three of them.

The endpoint is also the one call in the plugin that carries **no signature**, because the caller has
nothing to sign with yet. That is modelled as a flag on `HttpCall` rather than as a second transport,
so departure D20's "one place a request actually happens" still holds — a fifth copy-pasted request
method for this would be v2's mistake in miniature.

**The wait on the claim is derived, not guessed, and a transport failure never claims the code is
unspent.** `HttpURLConnection` applies its timeout twice — once to connect, once to read — so the
real worst case of a `ClaimClient.TIMEOUT_MS` request is nearly `2 × TIMEOUT_MS`, which is the same
reason `JOIN_SLACK_MS` exists on the login path (D16). A wait shorter than that is the bug the gate
review caught: the `get()` abandons the future while `supplyAsync` keeps running, the bot still spends
the code and mints a token nobody reads, and the operator is told "nothing has changed, and the code
has not been used" — both false. The wait is `2 × TIMEOUT_MS + slack`, and on any transport failure
(timeout, `IOException`, interrupt) the message becomes "the code may already have been used; if this
server does not connect shortly, mint a new one".

### D66 — the endpoint is validated before the code is spent, and it is a security boundary

**New in 1e**, and the gate review's "do not ship without this".

`/hd setup [endpoint]` writes whatever it is handed to `bootstrap.yml`, and from then on that URL is
the bot: it chooses the token, answers the login gate, pushes the role-sync snapshots that grant
LuckPerms groups, and — through the offenses module dispatching the punishment it is handed — runs
console commands of its choosing. A typo'd or hostile endpoint is therefore **remote code execution
on that server**, and a plain `http://` endpoint leaks the token in cleartext.

`BotEndpoint.validate` applies the equivalent of `DownloadPolicy`'s jar guard, *before the code is
spent* so a rejection costs nothing:

- **HTTPS for a public host; http allowed for a loopback or private one** — a self-hosted bot on a
  LAN and the smoke harness's `http://stub-bot:8080` are legitimate and have no certificate. "Private"
  is decided from the host string with **no DNS lookup** (an IP literal is range-checked; a
  single-label name like `stub-bot` cannot be a public FQDN), because resolving a name here would
  itself be a network call driven by operator input.
- **No path, query, userinfo or fragment** — the endpoint is a base URL the client concatenates
  onto, and a `user:pass@` authority is a credential-in-a-config smell that has no business here.

The safe default to be wrong in is "assume public", so a genuinely-private host misjudged as public
costs its operator a `https://` they have to type, while the reverse would wave a cleartext token onto
the internet.

### D67 — v2's global enable/disable becomes a per-module *local* override

**v2:** `/hwl enable` / `/hwl disable` — a global switch (`config.enabled`) that turned all whitelist
checking on or off.
**v3:** `/hd disable [module]` / `/hd enable <module>` — a per-module override, persisted in
`bootstrap.yml`, that **wins over the dashboard** until cleared.

Module state in v3 is dashboard-owned and arrives over the tunnel, which is right almost always and
exactly wrong in the one case an operator most needs a lever: the whitelist is refusing everybody and
the bot cannot be reached to turn it off. So `/hd disable` writes a local set the module manager
subtracts from every desired set — a module named there is not started even if a `config.push` says
it should be, and it stays off across a restart because it is on disk. `/hd disable` with no argument
targets the `whitelist` module, which is what v2's bare `/hwl disable` did ("let everyone in").
`/hd status` lists what is locally off so it is never a silent mystery, and `/hd modules` stops
telling an operator to use the dashboard when the tunnel is down — it points at this instead.

The verbs were dropped in 1e's first cut with no replacement and no entry, which the gate review
caught: a tree called "full" that quietly lost v2's safety valve is a parity regression whether or
not anyone reaches for it.

### D68 — a few operational knobs live in `bootstrap.yml`, because the dashboard cannot deliver them

**New in 1e**, and a stated exception to D17's "everything but the credentials is remote config".

Three sets of settings moved *out* of remote config and into `bootstrap.yml`, each because the
dashboard genuinely cannot own it:

- **The login budget** (`timeoutMs`, `retries`, `retryDelayMs`). These shape the very request that
  would *fetch* the dashboard's config, so a server that got them wrong could never load the settings
  that would fix them. They also had to be a real thing a migration preserves: v2 shipped
  `timeout: 1500, retries: 1`, and inheriting v3's `5000 × 3` defaults balloons a tuned v2 server's
  login budget from ~1.5s to ~18s. `ApiSettingsFactory` reads them; `ApiSettings` clamps them, so a
  nonsense value cannot break the client. (This also corrects `DEFAULT_RETRIES`' old claim to "match
  v2's shipped config" — v2 shipped 1, not 3; v3's 3 is a deliberate resilience choice, and the
  migration overrides it with the operator's real value.)
- **The self-updater's knobs** (`updatesCheckEnabled`, `updatesNotifyAdmins`,
  `updatesCheckIntervalHours`). v3 has no `updates` capability, so the bot's `config.push` narrowing
  drops an `updates` section before it reaches the plugin — a dashboard value there would be
  permanently unread. Local is the only place an operator can actually turn the check off, which v2
  could.
- **The local module-disable set** (`disabledModules`) — departure D67.

Every one of these fails D17's test in the same way: *the dashboard cannot deliver it, and a broken
server still has to read it.* That, and only that, is what earns a field a place in `bootstrap.yml`.

### D69 — health reporting is a module an operator can switch off, and it defaults to on

**v2:** the heartbeat carried a health snapshot unconditionally. There was no capability for it, no
setting, and no way to stop it.
**v3:** `health@1` is a declared capability backed by a real module, and the heartbeat's health
payload is gated on that module's enabled state. **The `ping` is not gated.**

**Found live, on a real server.** A v3 plugin connected declaring
`["whitelist@1", "rolesync@1", "console@1"]` while sending health frames on every heartbeat — the
frames that drive `lastPing`, the bot's health-history ring buffer and its `low_tps`,
`player_surge` and `offline` alerts. The bot advertises `managedModules: ["whitelist", "rolesync",
"console", "health"]`, so the dashboard compared the two, found no `health` capability, and rendered
a **locked** row reading *"Health reporting — Not available in this plugin build"* about a feature
the jar was demonstrably exercising at that moment. The UI was stating something false about the jar.

The cause was structural rather than a missing string: health was emitted by **core** — the tunnel
heartbeat piggybacking a payload from the injected `HealthSnapshotSource` — so no feature module
existed to contribute a capability. Adding the constant to `identify` alone would have fixed the lie
and left the row a dead switch, which is the same lie one click later. So health became what the
capability list already claimed it was:

- **`HealthModule`** (in core, registered by `HeimdallRuntime` itself — core must not depend on the
  feature modules, and this one is core's own) declares `Capabilities.HEALTH` and does exactly one
  thing on enable and disable: flips `TunnelClient.setHealthReportingEnabled`.
- **The gate is in `TunnelHeartbeat.sendHealth()`**, *after* the ping has been written. Health
  doubles as a liveness signal — the bot's 90-second sweep refreshes last-seen on `pong` **and** on
  `health` — so gating the tick rather than the payload would have every server with health switched
  off reaped as dead ninety seconds later. An operator asking to stop publishing TPS is not asking
  to be marked offline.
- **Registered, not enabled**, so the capability is declared from construction. Departure D55 in
  full: a jar that declared `health@1` only once health was running could never be told to run it.

**The default is the part that needed care.** Making health a module subjects it to
`enabledModuleIds()`, and a module entry the bot never mentions parses as `enabled: false` — the
right answer for an unknown module and the wrong one here. A naive version of this change would
therefore have silently switched health **off** on every server that had not yet received a push:
every fresh install, every server whose bot is unreachable, every one in v2-compat, every
unregistered one. So the default is on, twice over and independently:

1. `TunnelClient`'s flag starts `true`, so a tunnel whose reconcile never ran — including every
   tunnel unit test — behaves exactly as it did before this existed; and
2. `HeimdallRuntime`'s **built-in config defaults** now carry `health: {enabled: true}`, which the
   `live push > disk cache > built-in defaults` overlay preserves for any document that does not
   mention health.

Only an explicit `health: {enabled: false}` from the dashboard turns it off. `/hd disable health`
reaches it too, because it is a real module rather than a special case — departure D67 applies to it
for free.

### D70 — v2's directory names are copied out of v2, and "nothing found" is no longer always silent

**v2:** `plugins/HeimdallWhitelist/` on Bukkit (`plugin.yml` `name:`) and
`plugins/heimdall-whitelist/` on Velocity (`@Plugin(id = …)`), because each platform derives a
plugin's data directory from a different declaration.
**v3:** both spelled out as constants in `MigrationBoot`, each one a verbatim copy of v2's own
declaration, each pinned by a test that cites where it came from.

**Found live, on a real Velocity network.** `V2_VELOCITY_DIRECTORY` was `heimdallwhitelist` — v2's
*display name*, hand-lowercased, on the reasoning that "Velocity ids are lower-case". Velocity does
lower-case its ids, but v2's id is `heimdall-whitelist`, hyphen included, and has been in every
release from v2.0.0 to v2.4.0. So on a case-sensitive filesystem the migration searched a directory
no v2 install has ever had, found nothing, and the proxy booted with no credentials and the perfectly
ordinary line *"no bootstrap.yml yet"*. Bukkit was right for a reason that does not generalise: its
constant came from `plugin.yml`'s `name:`, which is what Bukkit actually uses.

**The lesson is about the test, not the constant — and the precise diagnosis is worse than "a bad
fixture".** It is tempting to say the fixture agreed with the constant and so validated the mistake.
That is not what happened: **no test referenced either constant at all.** The migration tests
exercised `V2Migration` directly, passing search directories they had built and named themselves
(`root.resolve("HeimdallWhitelist")` — a string literal that happened to be right, and would have
stayed green whatever `MigrationBoot` said). The one end-to-end row that *did* use the production
path, `paper-migrate` in the connected smoke, ran on Bukkit only. So `V2_VELOCITY_DIRECTORY` had
**zero** coverage — not weak coverage, none — and shipped on nothing but its author's reasoning about
how Velocity derives directory names.

Two things follow, and both are now in place:

- **A name that is not ours to choose is checked against the thing that chose it.** `MigrationBootTest`
  pins each constant with the v2 declaration and the tag range it holds across quoted in the comment,
  and migrates end to end *through* `MigrationBoot.migrate` on the real `plugins/heimdall-whitelist/`
  layout — so the constant is used, not compared against a second copy of the same guess.
- **The smoke matrix has a `velocity-migrate` row.** Its absence was never a harness limitation: the
  migrate assertions wait on log lines and then read the host file system, needing no console, and
  the proxy branch already mounts its plugins directory read-write and stages files before boot. It
  simply did not exist. `migrate` is the one mode whose *inputs* differ per platform — different
  directory name and a different file format — so running it on one platform was always going to miss
  half of it. The matrix guard that used to force every non-`configured` row onto Bukkit now applies
  to `setup` alone, with the reason spelled out next to it.

**One consequence of the fix, for anyone supporting an upgrade.** With the right directory name, a
Velocity proxy that still has *both* jars in `plugins/` — the two declare different ids, so both
load — will now have its live v2 `config.json` renamed to `config.json.v2-backup` on the first v3
boot. That is the same non-destructive move Bukkit has always made (nothing is deleted, and rule
three of "never destructive" still holds), but it is newly *reachable* on the proxy, and a v2 plugin
still running beside v3 will not find its config on the boot after that. Remove the v2 jar.

**And the silence was the other half of the cost.** `V2Migration.run`'s not-found branch is
deliberately silent — a fresh install has no v2 config and does not need to be told so — but a
botched upgrade produces the *identical* observable: no bootstrap, no migration, a server asking to
be set up. That is why this survived deployment and then cost a debugging session. So the branch now
distinguishes the two cases: still silent when nothing beside the plugin looks like a v2 install, and
one INFO line when something does, naming every directory searched (and whether it exists), every
v2-looking directory found beside them, and what each of those holds. Matching is deliberately
loose — case-insensitive, separators stripped, so `HeimdallWhitelist`, `heimdall-whitelist` and
`heimdall_whitelist` all count — because the whole point is to catch a spelling the plugin did *not*
expect. A check that only recognised the expected spelling would be the original bug again.

The closing advice is branched, because the two near misses have opposite fixes: a candidate that was
*not* searched means the directory name is wrong ("move the config into one of the directories
searched"), while a candidate that *was* searched means the name is right and the file inside it is
wrong ("check the file name"), and giving the second operator the first instruction is telling them
to do what they have already done. The whole diagnostic is wrapped in a `catch (RuntimeException)`,
because it walks directories nobody asked it to walk and `V2Migration.run` promises never to throw —
a log line failing must not be what stops a server booting.

### D71 — the dashboard's three on-demand requests are tunnel-level, not module features

**v2:** `get_players`, `run_command` and `probe_player` were handled inline in each platform's entry
point, unconditionally, whenever the tunnel was up. v2 had no module system, so there was nothing
that could have switched them off.
**v3:** the same three are subscribed by `RemoteRequestWiring`, called once from
`HeimdallRuntime.start()`. **No module owns any of them and no dashboard toggle can turn one off.**
The server's owner can refuse `run_command` locally; see the first consequence below.

`update` in `UpdateWiring` is the same *category* — a property of having a tunnel rather than a
feature a guild opts into — but not the same placement, and the difference is worth not blurring:
`UpdateWiring.install` is called from the two platform bootstraps, because it needs a
platform-specific `UpdateInstaller`. Nothing here needs anything a `PlatformFacade` cannot supply, so
this is installed once, in core, rather than twice.

**Found live, on a real Velocity proxy running 3.0.0-rc.2.** v3 had every piece of the reply path —
`TunnelBus.reply`, the correlation map keyed on the echoed id, the dispatcher's subscription step —
and *nothing subscribed to the requests*. So all three frames fell through to the "no handler for
tunnel message" debug line and were never answered. The dashboard's Online Players panel 504ed after
ten seconds; from the outside, a missing subscription is indistinguishable from a server that is down.

The placement question is real and has a defensible wrong answer. `run_command` looks like it belongs
in `module-console`, and `get_players` looks like it could be a roster module. Both are rejected for
the same reason: a guild that switched off console *streaming* would find the dashboard's console
*command box* had silently stopped working, with the dashboard still offering it — a behaviour change
from v2 and from what the dashboard's own permission model (`useWebSocket`) says gates that button.
These are properties of **having a tunnel**, so they are wired where the tunnel is.

Consequences worth stating, because they are what a future reader will want to re-litigate:

- **`run_command` has two local off switches, and both answer.** `remoteCommands: false` in
  `bootstrap.yml`, and `/hd disable console`, because someone who switches the console module off on
  the server itself expects the dashboard to have no console there. Both live on the server, so the
  bot cannot lift them, and the reply says the command was refused rather than leaving the request to
  time out. Both fail closed: any `remoteCommands` entry that is not plainly true counts as off, a
  save keeps an "off" it finds on disk rather than writing the running value over it, a reload that
  cannot read the file keeps what is running, and a boot that cannot read it starts with both
  switches off. `BootstrapStore` reads the raw text as well as the parsed document for this, because
  the parser keeps the last of two duplicate keys and rejects `remoteCommands:false` outright. A boot
  on an unreadable file switches off no other module: the rest protect the server, so turning them
  off would open it. The dashboard's own console toggle
  still controls only the stream, for the reason above. Every command is logged on the server, with
  the frame's optional `actor` when the bot sends one.
- **They are subscribed before `start()`'s not-configured early return.** Subscriptions live on the
  client rather than on a socket, so they survive every reconnect and are already in place when
  `/hd setup` brings a tunnel up without a restart — departure D56's shape again.
- **All three run on `heimdall-io`, and both asynchronous continuations name that executor too.** A
  handler on the socket's reading thread stops the tunnel reading, and the bot's sweep then reaps a
  link that is working (departure D27). `run_command` matters most: its future completes on the
  *server's main thread* on Bukkit, and replying there would put a socket write on the tick loop.
- **`TunnelClient.hasSubscribers`** exists so a test can assert that the wiring step ran, not merely
  that the class it would have called is correct. That distinction is the entire bug above.
- **`probe_player` arms its own 10-second deadline** on `heimdall-sched`, cancelled if Trace answers
  first, with a compare-and-set so exactly one of the two can reply. It is the only one of the three
  whose answer comes from *another plugin*, and a `CompletableFuture` a third party never completes
  reproduces this whole departure's bug one layer further out — where it is much harder to attribute.
  Ten seconds because the bot's own probe route waits fifteen: a deadline at or above the caller's is
  not a deadline. Not `heimdall-ws`, whose javadoc reserves it for the tunnel's own sense of time.

**The Bukkit roster read is retried, not merely copied.** `Bukkit.getOnlinePlayers()` is a live
transforming view over `PlayerList`'s plain `ArrayList`, mutated on the main thread; copying it from
`heimdall-io` can throw `ConcurrentModificationException`, or `IndexOutOfBoundsException` where the
view's `size()` and `get()` disagree for an instant. Escaping, that lands in the handler and becomes
`{players: [], error: …}` — an empty Online Players panel on a busy server, which is the same symptom
this departure is about. Five attempts, then throw: a race is momentary by definition, so a second
attempt essentially always wins, and five consecutive failures is something other than a race. It
throws rather than answering "nobody is online", because a failure disguised as an ordinary state is
one nothing downstream can detect. `PlayerDirectory.onlinePlayers` now says so — the previous claim
that these reads were "a read of a concurrent map inside CraftBukkit and safe from any thread" was
simply false, and v2 having the same race is not a reason to keep a comment that lies.

The roster payload's per-platform third column — `ip` on the Bukkit family, `server` on a proxy — is
v2's, kept exactly, including the literal `"unknown"` both platforms fall back to. Core owns `uuid`
and `username` and writes them once; the platform contributes its own key through
`PlayerDirectory.describe`. The alternative — each platform assembling the whole row — is how v2's two
entry points drifted apart in the first place. A proxy deliberately does **not** report an address,
even though it knows one: v2's proxy roster had no such column and quietly starting to publish every
proxied player's IP is not a change a roster reply gets to make on the way past.

### D72 — a console command the server does not have is reported, not acknowledged

**v2:** `run_command` replied `{"output": "Command dispatched: <cmd>"}` whether or not the verb
existed, because it discarded the platform's own boolean.
**v3:** `ConsoleBridge.dispatchCommand` fails with `UnknownCommandException` (departure D59's
subject), and the handler carries that through as `{"output": "no such command: <cmd>"}`. The
successful case reports the bridge's own acknowledgement — `dispatched: <cmd>` — so the operator who
clicked the dashboard button and the operator who typed the command get the same account of the same
event.

The reply *shape* is v2's — `command_result`, one `output` key, which is the only key the dashboard
reads — so nothing downstream changes. What changes is that the sentence is true. An operator who
typed a verb this server does not have was previously told it ran.

Two smaller corrections ride along, both of the same family as the one D71 is about:

- **An empty `command` is answered.** v2 hit a bare `break` and replied nothing at all, so an empty
  console box burned the bot's whole request timeout on a mistake it could have been told about
  immediately.
- **A dispatch that throws is answered.** v2 had no such path, because it never read a result.

`probe_player` needed none of this: `Integrations.traceProbe` already answers with an error payload
for every reason it cannot help, which is v2's #797 / MC-12 fix generalised into the facade. The
handler adds only the two things that facade cannot see — a `uuid` that is not a uuid, and a future
that fails rather than completing. The error *strings* are v3's own wording rather than v2's, which
is deliberate: the shape (`{"error": "..."}`) is the contract, and the text is what an operator reads.

### D73 — a whitelist change is pushed, and the plugin answers it with a debounced pull

**v2:** the mirror was refreshed only by the pre-warm poll, on its interval. A player moved back to
*pending* on the dashboard stayed admitted for up to a full poll period — five minutes at the default
— and whoever had just revoked them watched them keep playing.
**v3:** the bot pushes a `whitelist_changed` **notification** (a real nanoid `id`, an empty payload,
no reply expected) to the v3 connections of the affected guild, and the whitelist module turns it into
one `syncNow()` within ~2s.

Four decisions inside that sentence:

- **A notification, not a diff.** The frame carries nothing. The bot is the source of truth and the
  plugin already has a conditional sync endpoint; a diff on the wire would be a second, weaker copy of
  it — and one that could disagree.
- **Debounced.** A bulk import fires one notification per row, and fifty full syncs back to back would
  land on the single `heimdall-sched` thread that also runs the pre-warm poll and the expiry sweep.
  `WhitelistChangeNudge` arms one one-shot per burst. The ETag makes a no-op sync a 304, so
  over-nudging is cheap — but cheap is not a reason to leave it unbounded.
- **Disarmed before the sync runs, not after**, so a change landing while a sync is in flight arms a
  fresh one rather than being absorbed by a run that started before it happened. Absorbing it would
  lose exactly the revocation the mechanism exists to deliver.
- **Silence when the module is off.** The subscription is made in `enable()` and unwound by the
  context on disable, so a guild with the whitelist module switched off receives the frame, finds
  nothing subscribed, and it is written off with a debug line. There is no mirror to refresh and no
  login decision being made; and because it is a notification, saying nothing costs the bot nothing.

The nudge owns its `ScheduledFuture` rather than registering it through `ModuleContext`, for the same
reason `HeimdallConsoleModule` owns its log tap: the context's tracking bag is unbounded and only
emptied on disable, so a handle per nudge would accumulate one entry every couple of seconds for as
long as the whitelist kept changing. `disable()` closing it is therefore load-bearing.

**The id is not a correlation.** The bot puts one on every frame because v2's `WebSocketClient`
dropped any frame lacking an `id` before dispatch. `TunnelDispatcher` consults the pending-request map
*before* the subscription registry, so a notification's id takes the correlation path first — it
misses silently (`PendingRequests.complete` returns `false` for an id nobody issued, and says nothing)
and falls through to the subscriber. Nothing auto-replies at any layer.

**How v2 reacts to this frame, since the bot may reach a v2 connection:** it is ignored. Both entry
points end their `switch` in a `default` that logs at debug and does nothing else —
`logger.debug("[WS] Unhandled message type: " + type)` on Velocity, wrapped in an explicit
`configProvider.getBoolean("logging.debug", false)` test, and the same line on Paper after first
offering the frame to the `HeimdallTunnel` SPI. `PaperLogger.debug` is itself gated on
`logging.debug`, so on a default install a `whitelist_changed` frame delivered to a v2 plugin produces
**no output at all** and no reply. The bot therefore does not have to filter to v3-only connections
for correctness; it may still choose to, to avoid the wasted frame.

### D74 — BungeeCord's API floor is a pinned release, chosen for what the code uses

**New in phase 2.** v2 had no BungeeCord build at all, so there is nothing to depart from — what
follows is the reasoning recorded so the next person does not re-litigate it.

`:platform-bungee` compiles against **`net.md-5:bungeecord-api:1.16-R0.4`**, which is neither the
latest nor an arbitrary old one. Three properties, in the order they decided it:

1. **It is the oldest `bungeecord-api` release on Maven Central.** The published line starts at
   `1.16-R0.1`; everything older exists only as a `-SNAPSHOT` on the sunset OSSRH host. Every other
   platform API in this build is a snapshot for want of an alternative (`spigot-api`, `paper-api`,
   and `velocity-brigadier` transitively) — this one need not be, and a release cannot be re-resolved
   into something different on a cold CI runner.
2. **It is Java 8 bytecode**, so `--release 8` can read it. That is still true of `1.21-R0.4` today;
   it is the floor's job to keep being true when it stops being.
3. **Nothing that changed between it and `1.21-R0.4` can break this binding.** That is a weaker and
   more honest claim than "the API is identical", which it is not: `javap` over every type this
   module touches finds differences in eight of them. They fall into four kinds, and each kind is
   harmless for a specific reason:

   - **A superclass and constructor change on `PostLoginEvent`**, which went from `Event` to
     `AsyncEvent<PostLoginEvent>` and gained two constructor parameters. This is the only structural
     change in the set. `BungeeSessionListener` calls `getPlayer()`, which is declared on
     `PostLoginEvent` itself in both versions, so the compiled `invokevirtual` resolves either way;
     it never constructs the event, and BungeeCord's `EventBus` dispatches on the handler's declared
     parameter type, which is unchanged. Being an `AsyncEvent` now also means the event can be
     deferred — our handler registers no intent, so it never is.
   - **Added abstract methods on interfaces we only ever call**: `PendingConnection` gained
     `isTransferred`, `retrieveCookie` and `sendData`; `ProxiedPlayer` gained cookies, `transfer`,
     `getClientBrand`, dialogs and server links. Adding an abstract method breaks *implementors*, and
     nothing in `:platform-bungee` implements either interface. (The test does, through a
     `java.lang.reflect.Proxy`, which by construction satisfies whatever the interface has at
     runtime.)
   - **Package-private and protected signature changes inside `BaseComponent`/`TextComponent`**,
     where `toPlainText(StringBuilder)` and friends became `toPlainText(BaseComponent$StringVisitor)`.
     Those are not callable from another package at all. The `static` helpers this codebase actually
     uses — `TextComponent.fromLegacyText`, and `toPlainText`/`toLegacyText(BaseComponent...)` in the
     tests — are byte-for-byte the same. (Several public setters appear in the diff as moved rather
     than removed; they are present in both.)
   - **Purely additive members**, called by nothing here: `ProxyServer.unsafe()`, `LoginEvent`'s
     single-component `getReason`/`setReason`, `TextComponent.fromLegacy`/`fromArray`,
     `BaseComponent`'s shadow-colour, style and reset accessors, and `PluginDescription`'s library
     list. Two *constructors* also gained parameters — `PluginDescription` and `PluginManager` — and
     neither type is ever constructed by this module.

Compiling against the oldest thing that has what we need is what makes the runtime floor a property
of **what the code uses** rather than of whatever happened to be current the day it was written. Two
consequences show up in the code and are commented there: `TextComponent.fromLegacyText` and
`LoginEvent.setCancelReason(BaseComponent...)` are both deprecated on modern BungeeCord in favour of
single-component forms that arrived in the 1.20 line, and both are used anyway.
Deprecated-but-present beats absent-on-half-the-fleet — the same trade `Log4jConsoleTap`'s
four-argument `super` makes (D45).

The boot-smoke matrix runs `bungee-latest`, the newest BungeeCord release, which is classfile 61
and moved its own floor to Java 17 after the API version pinned here. It used to also run
`bungee-2000`, the last BungeeCord compiled at release 8, on a **Java 8** JRE. That build stopped being
downloadable when md-5 archived the ci.md-5.net Jenkins in 2025 (GitHub keeps only recent builds), so
the Java 8 proxy end is no longer booted by CI (smoke/README.md).

### D75 — the proxy's login gate defers, because BungeeCord's intents have no timeout

**New in phase 2.**

Every platform's login gate has to make a bounded network call to the bot. Where they run it differs,
and BungeeCord's is the only one where getting it wrong hangs a player forever.

| Platform | Event | Where the check runs |
|---|---|---|
| Bukkit | `AsyncPlayerPreLoginEvent` | on the connection's own thread — blocking there is the point of the event |
| Velocity | `LoginEvent` | on an event-executor thread; blocking is permitted |
| BungeeCord | `LoginEvent` | **on the connection's netty event loop** — blocking stalls every connection sharing it |

So on BungeeCord the handler returns immediately and the decision runs on `heimdall-io`, bracketed by
`event.registerIntent(plugin)` and `event.completeIntent(plugin)`. Two properties of `AsyncEvent`
shape everything about how that is written:

- **`registerIntent` must happen before the handler returns.** It `checkState`s that the event has not
  fired, and the event fires as soon as the last handler returns with no intents outstanding.
  Registering from the worker is a race that loses on an idle proxy.
- **Nothing times out an intent.** `AsyncEvent` holds a latch, a callback and no clock whatsoever. An
  intent that is never completed does not fail the login, or delay it, or log: that player's
  connection sits in the login state until they give up, and no supervisor anywhere in BungeeCord will
  notice.

`completeIntent` is therefore reached on **every** path, exactly once, through an `AtomicBoolean`
rather than through care: the allow path, the deny path, a pipeline that threw an `Error` past its own
containment, an executor that refused the task because the pools are shutting down, and an executor
that *accepted* the task and then dropped it — `HeimdallExecutors.shutdown` waits five seconds and
then calls `shutdownNow`, which discards anything still queued without running it. That last one is
reachable only on a standalone plugin disable under load, and is why the listeners are unregistered
first: by the time the pools stop, no new login can have entered the gate.

Exactly-once matters as much as at-least-once — `completeIntent` `checkState`s that an intent is
outstanding, so a second call throws on the netty event loop for a connection that has already been
let through.

**One hang is not ours to prevent, and it is worth writing down rather than implying it away.**
`AsyncEvent.postCall()` reads `latch.get()` and *then* sets `fired`; `completeIntent` decrements the
latch and only fires the callback if `fired` is already set. A completion that lands between those two
statements sees `fired == false`, decrements the latch to zero, and calls nobody — while `postCall`,
having already read a non-zero latch, also calls nobody. That is an upstream lost wakeup shared by
every intent-using BungeeCord plugin and not fixable from this side. It is narrow: the synchronous
paths above (a rejected executor, a missing uuid) complete before `postCall` runs at all, since they
are still inside the handler, so only a decision that finishes on `heimdall-io` within that window can
hit it.

The nine tests in `BungeeLoginListenerTest` drive the real `LoginEvent` and call `postCall()` where
BungeeCord's own `EventBus` calls it, so "the gate was released" is BungeeCord's latch reaching zero
rather than an assertion the suite invented.

`BungeeBootstrap.disable()` also unregisters the listeners explicitly, before stopping the runtime,
rather than leaving it to the proxy: BungeeCord unregisters a disabling plugin's listeners only on its
own shutdown path, and a login listener that outlived the pools would register an intent and then fail
to submit the work that completes it. The listener handles that case, but not being registered at all
is better than relying on it.

### D76 — the proxy's text boundary is a plain call, because BungeeCord is not Adventure

**New in phase 2.** The mirror image of D44, and worth recording precisely because it looks like the
same problem and is not.

Velocity's API is built on Adventure and Heimdall relocates its own copy, so the two `Component` types
collide and `VelocityText` must reflect. BungeeCord's text API is
`net.md_5.bungee.api.chat.BaseComponent`, which is not Adventure and matches no relocation pattern in
`:app`'s shadow configuration. There is no collision: Heimdall's `Component` and BungeeCord's
`BaseComponent` are two unrelated types, and converting between them is an ordinary method call.
`BungeeText` is nine lines to `VelocityText`'s three hundred.

The conversion is **legacy §-coded text** — `Msg.toLegacy` then `TextComponent.fromLegacyText` — which
is the same round trip the Bukkit binding uses for its kick screen and the Velocity one uses across its
reflective boundary, so a dashboard message renders identically on all three.

JSON was the alternative and was rejected: serialise with Adventure's Gson serializer, parse with
BungeeCord's `ComponentSerializer`. It preserves click and hover handlers, which nothing on any path
this bridge serves has (a kick screen, a command reply, a relayed message). Against that it would mean
shading `adventure-text-serializer-gson` for one platform, and pinning two JSON component *schemas*
against each other across the decade of protocol versions a single BungeeCord speaks. Legacy text is
the format both ends have always agreed on, which is the whole reason to use it.

Hex colours ride along in the `§x§R§R§G§G§B§B` form `Msg` already emits — vanilla's own
repeated-character encoding, which BungeeCord has parsed since 1.16 and which, as on 1.8.8, simply
never appears unless a dashboard template used a hex colour.

### D77 — the proxy's console tap is a JUL handler on the proxy's own logger

**New in phase 2.**

BungeeCord runs no log4j at any version, so the appender `Log4jConsoleTap` attaches would attach to
nothing. The platform-free half of that class — the ANSI strip, the bounded queue, the drain executor,
the re-entrancy guard, the dropped-consumer accounting and the attach-time self-test — moved into a
`ConsoleTap` base, and each backend supplies only what genuinely differs.

Two JUL-specific decisions, both of which fail silently if taken the other way:

- **The attach point is the proxy's own logger, never the JUL root.** `BungeeLogger` is constructed
  through `Logger`'s *protected* constructor, so it is not registered with the `LogManager` and has no
  parent, and it calls `setUseParentHandlers(false)` besides. A handler on `Logger.getLogger("")`
  attaches perfectly and captures nothing, which is indistinguishable from a quiet server. Every
  plugin's logger, by contrast, ends its constructor with `setParent(plugin.getProxy().getLogger())` —
  so one handler on the proxy logger sees the proxy's own lines and every plugin's. It is also why the
  self-test probe is logged on that logger rather than on a `com.heimdall.consoletap` one the way the
  log4j side does: a logger from `Logger.getLogger(name)` has the JUL root as its parent, so its
  records would never arrive and the self-test would fail on a working tap.
- **The level floor is the opposite comparison.** JUL's `intValue()` rises with severity and log4j's
  falls. Copying the log4j form across inverts the filter: every `FINE` line ships and nothing else
  does. Both ends are pinned in `JulConsoleTapTest`.

`WARNING` and `SEVERE` are mapped to `WARN` and `ERROR` on the way out. The console feed carries a
`level` string per line and the dashboard renders it, so a proxy sending `SEVERE` while every backend
behind it sends `ERROR` would be one feature displaying two vocabularies.

**Most lines arrive synchronously, which is the opposite of what `BungeeLogger` suggests.** That
class overrides `log(LogRecord)` to queue onto its own `LogDispatcher` thread — but `PluginLogger`
prefixes the plugin name and then calls `super.log(record)`, the *JDK's* `Logger.log`, which walks
`this` and its parents and calls `publish` on each logger's handlers itself. It never invokes the
parent logger's own `log`, so the queueing override is bypassed for anything logged through a child.
Every plugin's lines — the bulk of the feed, and Heimdall's own — therefore reach the handler on
whatever thread emitted them, a netty event loop included; only records logged *directly* on the
proxy logger, which is what BungeeCord's core does, ride the dispatcher.

Two consequences, both recorded in `JulConsoleTap`:

- capture is on a hot path and stays cheap — an `isEmpty()` check, one level comparison, a regex
  replace, a queue add and at most one `execute`. The fan-out is on `heimdall-io` either way;
- the re-entrancy guard **works** for the case that matters here. A Heimdall consumer that logs does
  so from the drain thread through Heimdall's own plugin logger, and its record comes straight back
  through `publish` on that same thread with the guard set, so it is dropped rather than fed back.

`ConsoleTap` states the limitation that remains rather than a flattering version of it: the guard is
thread-local, so it cannot see a line the backend hands to a thread of its own — Paper's async
loggers for everything, and on BungeeCord the lines the proxy logs directly. The rule in
`ConsoleBridge` — *a consumer must not log* — is the real protection; the guard is a second line of
defence for the cases it can see. Both the original wording and its first correction claimed more
than the code delivers, in opposite directions, which is why the mechanism is written out above
rather than summarised.

### D78 — there is no v2 migration on BungeeCord, and that is a constant rather than an omission

**New in phase 2.**

v2 shipped a Bukkit entry point and a Velocity entry point and nothing else, so no BungeeCord proxy in
the world has a `plugins/HeimdallWhitelist/` or `plugins/heimdall-whitelist/` of its own. The boot
still calls `MigrationBoot.migrate`, with `MigrationBoot.NO_V2_DIRECTORY` in place of a sibling
directory name.

Naming a directory anyway would be a guess presented as a fact in the one log line an operator reads
when an upgrade appears to have lost their configuration. Skipping the call entirely would cost two
things worth keeping:

- the plugin's **own** data directory is still searched, which is the same rule the other two platforms
  follow — *a config an operator has already dropped in by hand is the one they meant*;
- `V2Migration`'s near-miss diagnostic still runs. An operator who copies `plugins/HeimdallWhitelist/`
  across from a backend expecting it to be picked up is told where to put the file, instead of getting
  a silent unconfigured boot — which is the whole of D70.

Two tests pin the diagnostic **not** firing, and they are the ones worth having. The shaded jar is
called `heimdall-whitelist-<version>.jar` and sits in `plugins/`, right beside the searched directory —
and the near-miss test normalises hyphens and dots away, so its *name* matches "heimdall" +
"whitelist" exactly. Only the `isDirectory()` check stops every proxy in the fleet being told on every
boot that its own jar might be a misplaced v2 install, and nothing held that to account until now.

`connected.sh` refuses a `bungee` row in `migrate` mode outright, for the same reason: it would assert
against a fixture no operator has ever had, which is the mistake the `velocity-migrate` row exists to
have corrected, made in the opposite direction.

### D79 — the Discord chat bridge is a module, and relay-only is its shape rather than its policy

**New in 3.1.**

**v2:** no chat bridge at all. Chat relay was DiscordSRV's job, and a network that wanted both ran
both plugins.
**v3:** `:module-bridge`, declaring `bridge@1`, shipped in the same jar and toggled from the
dashboard like every other module.

The interesting part is not that it exists — it is that **chat is relayed and never stored**, and
that promise is kept by the shape of the code rather than by anybody remembering it. Core had
already done the hard half: a `ChatObserver` is read-only *by type*, `ChatPipeline` holds no buffer
and no history, and a reflection test in `PipelineTest` fails the build if any method there ever
returns a message the pipeline has already seen. This module is the first thing downstream of that
guarantee and keeps it the same way:

- **One holding point, and it is bounded.** A `FrameBatcher` queue per frame family — 500 items,
  drop-oldest, drained every second, discarded if there is no bot to send it to. No mirror, no file,
  no cache. `HeimdallBridgeModuleTest` carries `PipelineTest`'s reflection assertion forward in two
  forms, and the split is the interesting part. On `HeimdallBridgeModule` it matches the *whole
  generic return type* against the two value types, so `List<ChatLine>` and `Optional<ChatLine>` are
  caught as readily as a bare one. On `FrameBatcher` it is an **allow-list** — `void`, `boolean` and
  the integral counters, nothing else — because a name match cannot police that class at all: its
  queue is a `ConcurrentLinkedQueue<T>`, so the accessor the rule forbids has a return type that
  prints as `T` or `java.util.List<T>` and names no value type anywhere. That is precisely the one
  class the rule is about, so it gets the formulation that cannot be outrun by a return type nobody
  thought of; a future method that legitimately needs to return something else fails the build and
  has to be justified in review.
- **No log line carries a message body.** Counts and lengths only — including on the drop,
  disconnect and teardown paths, which is where such a rule is normally lost, and including the
  proxy listeners' error branches, which name the sender and not the sentence. One test floods the
  module, disconnects it, reconnects it and disables it, then asserts a known string never appeared
  in the log.
- **Drain-and-discard, on purpose.** `flush` always drains, and only then decides whether to send.
  The alternative grows a queue without bound while the bot is down. The cost lands more softly here
  than for the console: chat produced while Discord is unreachable *already happened in the game*,
  in front of the people it was addressed to, and replaying five minutes of it in a burst on
  reconnect would be worse than losing it.

**The batching is the console module's, transcribed rather than reinvented** — 1 s flush, per-flush
batch cap of 200, hard queue cap, tunnel snapshotted into a local before use so a concurrent
`disable()` cannot hand a running flush a half-torn reference. Those numbers have run in production
since v2's `ConsoleStreamer`. It is a shared class because the bridge needs the machinery twice, and
two hand-written copies are two places for a bound to drift — a drifted bound being invisible until
an out-of-memory hours later.

**`relayChat` is a setting, not an eligibility rule**, which is the same call the whitelist module
made with `enforceOnBackend`. `roles()` is empty, so a proxy is registered exactly as a backend is;
only the *default* depends on the role — on for `STANDALONE` and `ENFORCER`, off for `GATEKEEPER`.
That is the sanctioned topology (each backend relays its own chat, the proxy relays nothing, so
nothing is relayed twice), and an owner who wants proxy-origin relay flips the booleans in the
dashboard. A `roles()` exclusion would have marked the module `INELIGIBLE` on a proxy with no
dashboard toggle able to bring it back.

**The observer is registered from the config listener, not once at `enable()`.** A settings change
does not re-enable a module — `ModuleManager` reconciles on the `enabled` flag, which is exactly why
`ModuleContext.settings()` is documented as a live read. A module that decided at enable would be
stuck on whatever `relayChat` said at that moment, and the dashboard toggle would appear dead until
somebody switched the whole module off and on. `reconcileChatObserver()` is idempotent and runs on
both paths.

Only the **outbound** halves are gated (`relayEvents` is the second — D83). `bridge.discord` is
delivered whenever the module is enabled: a proxy that relays nothing outbound is still a perfectly
good place to show players what was said in Discord, and gating both directions on one boolean would
silently lose the inbound one.

### D80 — a death is its own notification, and it is a fact only backends have

**New in 3.1.**

**v2:** nothing. v2 had no session events at all.
**v3:** `PlayerSessionEvents` gains `death(player, deathMessage, timestampMs)` and
`PlayerDeathListener`, beside the existing join and quit.

**Why a second interface rather than a third verb on `PlayerSessionListener`.** Join and quit share
one interface because every consumer does the same thing with a different number — the whitelist
mirror slides an entry by its join window or its leave window. A death carries something neither of
them has: the server's own death message. Folding it in would mean either dropping that string or
handing every join listener a parameter that is always `null`. One extra interface is the smaller
change.

The *machinery* is still shared, and that is the point of the refactor that came with it: the
subscription type is now generic, so the deactivate-then-unlist rule, the `Throwable` containment
and the report-only-the-first-failure loop are written once for all three. A fourth notification is a
list and a dispatch call, not a second copy of the careful part.

**`MONITOR` on Bukkit is load-bearing here in a way it is not for a join.** `PlayerDeathEvent`
carries a *mutable* death message and every death-message plugin rewrites it below `MONITOR`, so
reading any earlier would relay the vanilla sentence on a server that had deliberately replaced it.
`BukkitDeathListenerTest` rewrites the message before dispatch and asserts the rewritten one is what
crosses.

**`null` is a real answer and is passed through as one.** `getDeathMessage()` is genuinely nullable —
a suppressing plugin, `/gamerule showDeathMessages false` — and a server that chose not to announce
a death chose that. The bridge omits `detail` from the frame entirely in that case rather than
sending an empty string, because "there was no death message" and "the death message was empty" are
different answers on the wire.

**There is no proxy counterpart, and that is a constant rather than a gap.** Neither Velocity nor
BungeeCord has a death event: a proxy never sees the game state that produces one. The backends
behind it run the same jar and report their own deaths, which is where the message is authoritative
anyway. A network running the plugin only on its proxy therefore gets chat and join/leave and no
deaths — a property of the deployment, stated in the module's javadoc, not something to compensate
for with a guess.

### D81 — the proxies observe chat, and still never cancel it

**New in 3.1. This reverses a phase-1 decision, and the reasoning that produced it is unchanged.**

**Phase 1:** `:platform-velocity` and `:platform-bungee` registered **no chat listener at all**, and
said so in three places each — the bootstrap's wiring method, the login listener's javadoc, and the
package javadoc. A proxy cannot cancel signed chat: since 1.19.1 the client signs its messages and
the backend validates them, so a proxy that dropped or edited one produces a client-side "chat
validation failure" disconnect rather than a moderated message, with nothing in any log pointing at
the plugin that did it.
**Phase 3:** both proxies register an **observe-only** chat listener.

Nothing about the prohibition changed. What changed is the question: *cancelling* signed chat is
forbidden, *reading* it never was, and a Discord relay only reads. Proxy-origin relay is worth
having — it works for a network that does not run the plugin on every backend — so the listeners
exist, they call no mutator, and the never-touch property is asserted on the **event's own state
after dispatch** rather than on "we did not call the setter". The second is a claim about the code;
only the first is a claim about the behaviour.

Both listeners deliberately go through the same `dispatchWithObservers` the Bukkit listener uses,
and **discard the verdict**. A proxy-only entry point straight to the observers would be a second
way into the pipeline, and the property that makes relay safe — "observers run only for messages
that were allowed" — would then hold on one platform and not the other. The one thing that would be
wrong is acting on the verdict by cancelling, so each suite has a test that registers a denying
interceptor and asserts the event is *still* untouched. That test is what stops somebody
"finishing" the listener later.

Two things are BungeeCord's alone, and are why its listener is not a transcription of Velocity's:

1. **`ChatEvent` fires in both directions.** It is a `TargetedEvent`, fired from `UpstreamBridge`
   when a player talks and again from `DownstreamBridge` when a server talks to a player. Relaying
   the second would ship every server message to Discord — *including this plugin's own
   Discord→Minecraft deliveries*, which is a loop rather than noise. Only a `ProxiedPlayer` sender
   is chat.
2. **Commands are excluded via `isCommand()`/`isProxyCommand()`**, not by testing for a leading
   slash, so a BungeeCord release that changes what counts as a command cannot quietly change what
   gets published. `/login hunter2` reaching a Discord channel is the failure being avoided.

**The listeners ship inert.** Registering one starts nothing: the bridge module's `relayChat`
defaults to `false` on `GATEKEEPER`, so on a stock proxy the pipeline has no observer attached and
the dispatch reaches nobody. Proxy-origin relay is an explicit per-network choice made in the
dashboard.

**Residual risk, open and named** (the same class as D43's second): observation of signed chat is
believed safe on both proxies because only cancellation and modification break the client's
validation — but that is asserted from API semantics, not demonstrated. The smoke matrix boots
servers, it does not join them, so no chat has ever been *observed* on a 1.21 client by any test
here either. The thirdplace test with proxy-origin enabled is the verification, and until it runs
the listeners' default-off is what keeps the risk bounded.

### D82 — player text crosses the wire verbatim; the bot owns every byte of rendering

**New in 3.1.**

**v2:** not applicable — no relay existed.
**v3:** `bridge.chat` carries exactly the string `ChatMessage.message()` held. Not trimmed, not
normalised, not colour-stripped, not truncated, not escaped.

`ChatMessage` already promised this of itself ("not trimmed and not normalised: a relay that
silently edits what a player typed is worse than one that does not relay at all"), and this entry
extends the promise to the wire, because the temptation to tidy up is greatest at exactly the point
where the text leaves the plugin.

The argument is not aesthetic. **Anything the plugin does to the text is a rule the operator cannot
see, cannot configure, and cannot change without a plugin release across their whole fleet.** The
bot renders — it resolves the dashboard's MiniMessage template, inserts the player's content *after*
formatting so it can never inject a colour code, applies the per-mapping filters, and coalesces for
the webhook rate limit. Every one of those is tunable without shipping a jar. A plugin-side `trim()`
is not, and it would silently disagree with the preview the dashboard showed.

The same rule runs in the other direction, for a different reason. `bridge.discord` carries a
**finished** legacy-§ string, so the plugin renders it with `Msg.legacy` rather than `Msg.plain`:
the user content in it was inserted after formatting, bot-side, which is what makes parsing § safe
there and would make it a colour-code injection anywhere else. It also keeps MiniMessage out of the
jar entirely — core's `Msg` deliberately has no parser — and keeps templates editable without a
release.

`HeimdallBridgeModuleTest` pins it with a line that is leading-space, trailing-space, `§`-coded,
`&`-coded and internally double-spaced all at once, because every one of those is something a
well-meaning relay might normalise. Adding `.trim()` to the observer fails exactly that test and
nothing else.

### D83 — `relayEvents` is the events half of the same choice, and its default is flat

**New in 3.1.**

**Before:** `relayChat` gated the chat half, and the three session enqueues — join, leave, death —
ran **unconditionally** whenever the module was enabled. There was no way to say "the proxy
announces joins, the backends only relay chat", which is a topology owners ask for.
**Now:** a flat per-server `relayEvents` boolean beside `relayChat`, gating all three kinds.

**Its default is `true` on every role, and that asymmetry with `relayChat` is the entry.** `relayChat`
defaults off on `GATEKEEPER` because it has to: chat is deduped nowhere, so a proxy relaying as well
as its backends genuinely puts every line into Discord twice, and the default has to encode a
topology to be correct out of the box.

**What decides `relayEvents`' default is upgrade continuity, and that reason carries it alone.**
Before the setting existed every enabled instance relayed its events; a flat `true` is exactly that
behaviour, so nobody's Discord goes quiet on upgrade. Any other default would silently stop relaying
for every deployment that takes the update.

The bot's duplicate drop is a **supporting** fact and must not be written down as more than it is.
It is why this default does not *also* have to encode a topology — but `dedupe.ts` describes itself
as "a defensive drop, not the mechanism", and it leaks in at least three documented ways: it matches
within a **~1 s timestamp bucket**, so instances whose clocks differ by more than that both get
through; a uuid-carrying observer and a name-only one build different keys; and an offline-mode
backend behind an online-mode proxy mints its own UUIDs, so the two observers genuinely disagree
about who the player is. Multiple origins therefore degrade to a **rare duplicate rather than a
guaranteed double**. That is a good reason not to need a role-derived default; it is not a licence to
call several origins safe, and earlier drafts of this entry did exactly that.

**Under per-server channel mappings the setting is load-bearing rather than merely tidy**, which is
the case that makes it more than ergonomics. `router.ts` filters mappings by the originating server
*before* it consults the deduper, so an event reaches only the channels mapped to the instance that
emitted it. With per-server mappings and two instances both relaying, the dedupe is keyed per
**guild** — so whichever frame lands first wins and suppresses its twin, and *which channel the join
appears in* becomes a race between a proxy and its backend. `relayEvents` is how an owner makes that
deterministic: name the origin, and the event lands in that server's channel every time.

It is a `DEFAULT_RELAY_EVENTS` constant rather than a `defaultRelayEvents(ServerRole)` sitting next
to `defaultRelayChat(ServerRole)`. The role does not enter into it, and a method that took one would
imply it might.

**The gate is at the enqueue, not in a reconcile — and that is a different mechanism for the same
requirement.** D79's liveness rule is unchanged and non-negotiable: a settings change does not
re-enable a module, so a dashboard flip has to take effect on a live `config.push`. `relayChat` buys
that with `reconcileChatObserver()`, which registers and unregisters the observer under
`observerLock`. Copying that three times — join, quit and death are three separate registrations —
would triple a check-then-act whose race already had to be fixed once, to buy nothing.

Reading `ModuleContext.settings()` at the enqueue satisfies the same requirement **by construction**:
`settings()` is documented as a live read, so there is no cached state to go stale, nothing to
reconcile, and no window in which a setting and a registration disagree. The cost is one volatile
read and a map lookup per event, against session events that arrive at human rates rather than
chat's hundreds a second. Cost is not what decides it, but it is what leaves the simple option open.

Chat is deliberately **not** moved to match, and that is not an inconsistency left lying around. An
unregistered `ChatObserver` is a *structural* statement — the pipeline cannot hand this module a
message it never subscribed to — and that is worth a registration lifecycle for the one thing here
carrying player-authored text. A join is the player's own name and a timestamp; there is no
equivalent property to buy, so there is nothing to pay for.

The three registrations gated here are also **the bridge's own and feed nothing else**. The whitelist
module slides its mirror on separate `onPlayerJoin`/`onPlayerQuit` registrations made from its own
`ModuleContext`, so declining to enqueue a relay frame cannot affect mirror extension. That was
checked rather than assumed, because "gate the listener" and "gate the enqueue" differ precisely when
a listener has a second consumer.

All three kinds go through one `relayEvent(...)` choke point rather than three copies of the check,
so a fourth notification kind added later is gated provided it is routed the same way. That is a
convention the file keeps and says it keeps, not a structural guarantee — the `events` batcher is an
ordinary field any method in the class could enqueue onto directly, and nothing fails a build if one
does. `HeimdallBridgeModuleTest` pins
the default on for all three roles, all three kinds stopping together, deaths specifically, a live
toggle off-and-back-on across version-bumped pushes, and independence from `relayChat` in both
directions.

### D57 — a mirror's window and ceiling are fixed when it is opened

**New in 1d.**

Everything the whitelist module reads from its settings is read live, at the point of use, because a
settings change does not re-enable a module and a field captured in `enable()` is permanently stale
after the first dashboard edit. Three values are the exception: `cacheWindow`, `maxExtensionHours`
and `outageHoldHours` (D95) are baked into the `MirrorPolicy` when the store is opened, so a change to any takes effect the
next time the module is enabled — toggling it off and on is enough.

Reopening the store in place was rejected. Two `MirrorStore`s over one file, one of them with a
debounced write still pending, is a way to lose the file — and losing the whitelist mirror is
precisely the thing that turns a bot outage into an outage for every player.

The module logs a warning naming the settings when it sees one of them change, because a setting
that appears to save and silently does nothing is worse than one that says when it will apply.

### D58 — an offline target is refused on every platform

**v2:** the Bukkit path resolved an offline player through `getOfflinePlayerIfCached`; the proxy path
refused outright.
**v3:** refused on both.

`PlayerDirectory` is online-only, and that is a decision rather than an omission: "resolve this name
to a UUID" has a different answer on every platform — Bukkit has a cache of everyone who has ever
joined, a Velocity proxy has nothing at all — the wrong answer is silent, and the bot already knows
the mapping.

v3 applies the proxy's behaviour everywhere rather than being right on one platform and differently
right on the other, because the failure mode is bad: a fabricated or mis-resolved UUID files the
infraction under an identity that never matches the player's real one, history splits in two, and
every escalation tier is computed from half a record (issue #797 / MC-7). It is discovered when a
repeat offender receives a first-offence warning.

Offending a logged-out player is a real workflow, so this is a **stated gap, not a closed question**.
Closing it properly means asking the bot to resolve the name, since it holds the link records and its
answer is identical on every platform. That is a new endpoint, so 1e or 1f — not a `PlayerDirectory`
extension invented in a module.

### D59 — `/offend` always dispatches as the console

**v2:** `player.performCommand(...)` when a player issued it, console dispatch otherwise.
**v3:** always the console.

v2's split meant the punishment plugin re-checked *the moderator's* permissions, so the same offence
landed or did not depending on who reported it — while the bot recorded the infraction either way.
An infraction with no punishment attached to it, silently, for some staff and not others.

### D84 - the persisted identity is bound to the instance that wrote it

**New in 3.1.**

**Before:** `bootstrap.yml` held a `serverId` and nothing else about where it lived. Copy the
directory, or restore a backup onto a second box, and both servers dialled the tunnel with the same
`serverId`. The bot is last-wins per `serverId`, so the two evicted each other in a loop: whichever
reconnected most recently owned the link, and every command, whitelist push and chat relay went to
whichever one that happened to be. Nothing in the plugin, the console or `/hd status` said so. Two
Purpur servers ran like that for hours before anyone worked out why the bridge kept moving.

**Now:** the file also records **which instance it was set up on**, and the plugin checks that
against the instance it is booting on before it dials.

`InstanceFingerprint` is two tiers, and the tier is the whole reason the policy has a middle setting:

- **`panel:<uuid>`** - the `P_SERVER_UUID` environment variable that Pterodactyl, Pelican and their
  forks set per server. It is issued by the panel, it is unique, and it follows the *server* rather
  than the disk. A panel fingerprint that does not match is a copy, with no useful ambiguity left in
  it.
- **`host:<hostname>|<realpath>`** - the fallback, from `/etc/hostname` (then `HOSTNAME`, then
  `COMPUTERNAME`, then `unknown-host`) and the resolved absolute path of the plugin's data
  directory. That pair is not authoritative: a container that gets a fresh hostname on every
  restart, a bind mount that moves, or a rename of the server directory all change it without
  anything being copied. There is deliberately **no DNS lookup** at the end of that list:
  `InetAddress.getLocalHost()` blocks on the resolver, this runs on the thread enabling the plugin,
  and a box with a broken resolver would hold the whole server's boot open to learn a name that is
  about to be called `unknown-host` anyway. `unknown-host` costs nothing that matters, because the
  path half still tells two copies on one box apart.

So the check has three settings and its default is deliberately not the strict one:

| `identityCheck` | mismatch on a `panel:` fingerprint | mismatch on a `host:` fingerprint |
|---|---|---|
| `auto` (default) | refuse to dial, warn every 15 minutes | dial anyway, warn every 15 minutes |
| `strict` | refuse to dial | refuse to dial |
| `off` | no check at all | no check at all |

**`auto` is a statement about evidence, not a compromise.** A wrong panel uuid is proof; refusing on
it costs a copied server a `/hd identity reset` it needed to run anyway. A wrong host string is a
guess, and a plugin that will not connect because someone renamed a directory is a worse failure than
the one being prevented - the operator did not do anything wrong, the tunnel is down, and the console
line blames a rename. The advisory case still warns on the same 15-minute cadence, so the evidence is
in front of whoever goes looking, and `strict` is one line away for anyone who would rather have the
refusal.

**The check cannot live on the dashboard, and that is why a second knob exists in a file whose stated
job is to hold as little as possible.** Everything else configurable moved server-side precisely so
`bootstrap.yml` stays four lines. This one runs *before* the tunnel is dialled, to decide whether to
dial it; a value fetched over that tunnel is not available to the decision that gates it. The
fingerprint has the same shape of reason: it is what the local file claims about itself, so it
belongs in the local file.

**The guard is pure and the runtime owns every side effect.** `IdentityGuard.evaluate` takes the
config and the current fingerprint and returns a `Decision` - one of `NOT_SET_UP`, `DISABLED`,
`ADOPTED`, `BOUND`, `MISMATCH_BLOCKED`, `MISMATCH_ADVISORY` - with no logging, no file write and no
scheduler. `HeimdallRuntime` does the writing, the warning and the refusal to dial, under the same
`reconfigureLock` that `reload` and `applySetup` take, so the decision cannot interleave with a
reconfigure.

**An existing install upgrades silently, and that is the `ADOPTED` state.** A file written before 3.1
has neither key, so it loads as `identityCheck: auto` with an empty fingerprint, takes the `ADOPTED`
branch on its first configured boot, writes the current fingerprint back best-effort and connects
exactly as before. A failed write is a warning and not a refusal: the in-memory config carries the
fingerprint for that run, and the adopt is retried next boot. Nobody has to know the feature shipped
until the day it saves them.

**The two remedies are `/hd identity adopt` and `/hd identity reset confirm`, and they are different
answers to the same warning.** A server that *moved* is still the same server: `adopt` rebinds the
existing `serverId` to the new instance and dials. A server that is a *copy* must not keep the
`serverId` at all: `reset confirm` clears `tokenId`, `token`, `serverId`, the cached guild and the
fingerprint, keeps the endpoint and the role, and leaves the install ready for a fresh `/hd setup`
with its own code. The warning names both, because the plugin cannot tell which happened and the
operator always can.

**The digest, not the value, goes over the wire.** The handshake's `ServerIdentity.extra` carries
`instanceFingerprint` as a SHA-256 hex digest, so the bot can tell two instances apart, and see that
a `serverId` it already knows is now being presented by a different one, without ever being told a
hostname or a filesystem path.

### D85 - the bridge follows ChatControl's channels, and fails closed when it cannot see them

**New in 3.1.**

**Before:** the Bukkit chat listener relayed every line at `NORMAL` priority of
`AsyncPlayerChatEvent`, through `dispatchWithObservers`. On a server running ChatControl channels
that is before ChatControl has decided which channel a line belongs to (on Paper it decides in the
Adventure chat event, which fires after the legacy one), and nothing in the plugin knew channels
existed. A line typed into `staff` reached Discord as public chat, and a Discord message was shown to
everybody online whatever channel its mapping was meant for.
**Now:** the plugin knows about ChatControl's channels, tells the bot what they are, tags each
channel line with its channel, and relays only the channels the bot says this server relays.

**The seam.** `ChatMessage` gains an optional `channel()`, `ChatPipeline` gains `notifyObservers()`
(the observer half of `dispatchWithObservers`, split out), and core gains `ChatChannels` behind a
default `Integrations.chatChannels()` that answers `NONE`. Both proxies need no change: chat on a
proxy is one room. ChatControl is reached reflectively from `:platform-bukkit`
(`ChatControlChannels`), through its own class loader, because it is paid, unpublished, and not a
dependency anything can compile against.

**Where relay happens moved.** 3.1 moved it only when ChatControl was installed; since then it
applies to every backend (D96), and what follows describes the ChatControl half. `NORMAL` runs the checks only (`dispatch`), so a muted player is still blocked
before anything is delivered, and relay happens later. Which path a line takes is decided once, at
`LOWEST`, and carried to the later handlers in a per-thread state, so a ChatControl that becomes
visible half-way through a line cannot make it relay twice.

- **A line delivered into a channel** is relayed from ChatControl's own `ChannelPostChatEvent`, at
  `MONITOR`. This also covers lines sent by command (`/ch send`), which never fire a Bukkit chat
  event. It runs `dispatch` again, read-only, so a muted player whose line ChatControl delivered
  anyway is still not relayed, and it never cancels ChatControl's event. `isCancelledSilently()`
  lines (shadow-blocked by ChatControl's rules, visible only to the sender) are never relayed, and
  only a `Player` sender is chat. A legacy chat line from a player ChatControl routes into a channel
  (`Channel.isUsingChannels`) is never relayed from the chat listener.
- **Any other line** is relayed untagged, but only once ChatControl has finished with it, and where
  that happens differs by server:
  - **Spigot:** ChatControl works in the legacy `AsyncPlayerChatEvent`, so the relay runs at that
    event's `MONITOR`.
  - **Paper:** ChatControl (default `Chat_Listener_Priority` `HIGH-MODERN`) does all of its work
    in Paper's `AsyncChatEvent`: mutes, rules, the no-write checks, and private-message auto-mode,
    which after `/tell bob` re-sends each chat line as a `/tell` and cancels the chat event.
    Paper fires that event **after** the legacy one, on the same thread. In `ChatProcessor.process`
    (PaperMC/Paper `main`, read for this change) the legacy async event is posted first, then the
    sync `PlayerChatEvent` on the main thread if it has listeners (waited for), then
    `processModern` posts `AsyncChatEvent` on the calling thread with the legacy cancelled flag
    carried over. It is posted even when cancelled. Relaying at the legacy `MONITOR` would have
    published private messages, ChatControl-muted players and rule-blocked lines under
    ChatControl's default config. So where `AsyncChatEvent` exists, the legacy `MONITOR` only
    **parks** the line in a `ThreadLocal`. A `MONITOR` executor on `AsyncChatEvent`, registered
    by class name and reading only Bukkit's `Event`, `Cancellable` and `PlayerEvent` types plus
    one reflective `viewers()` call treated as a plain collection (the Adventure `message()` is
    never touched, so the shading problem of D43 does not arise), takes it back. It relays the
    line only if the event is not cancelled and belongs to the same sender. The `ThreadLocal` is
    reset at the legacy `LOWEST`, so a line that never reached the second half cannot be picked up
    by a later one. If the class exists but the executor cannot be registered, nothing is relayed
    untagged and that is logged once. It never falls back to the legacy `MONITOR`.

**Shadow-blocks for players outside channels.** ChatControl can shadow-block a line without
cancelling it, by shrinking its audience to the sender. So the untagged relay also drops a line whose
audience has no players at all, or only the sender while somebody else is online: the legacy
recipients on Spigot, the `AsyncChatEvent` viewers on Paper (where the console is also a viewer and
is not counted). Only `Player` instances are counted. A genuinely private line nobody else could see
is dropped by the same rule, which is the accepted direction.

`ChatChannelProxyEvent`, ChatControl's event for a line forwarded from another backend, is
deliberately not hooked: the backend it was typed on relays its own chat, so hooking it would relay
every network line once per server. `ChatControlAPI.sendMessage` is deliberately not used for the
inbound direction: it re-runs ChatControl's pipeline as the sender and fires the post event again,
which would loop every Discord line straight back to Discord.

**The switch is presence, not health.** If ChatControl is installed but a class Heimdall needs has
moved (a ChatControl update), the integration reports `broken`, the untagged relay relays nothing
and logs that once, and inbound messages are dropped. A broken hook that fell back to relaying at
`NORMAL` would leak exactly when the code that understands channels stopped working.

Two kinds of failure are told apart. A **resolution** failure (a missing class, method or field, a
type that is not what it was, a linkage error, a hook that cannot be registered) is permanent for the
boot. **ChatControl's own code throwing** while Heimdall calls it (an `InvocationTargetException`, for
example `getOnlinePlayers()` racing a player who just quit) fails closed for that one call only: the
member lookup comes back empty, the line is dropped, and a warning naming the exception's class (never
its message) is logged at most once a minute. A channel *listing* that throws that way answers the
last names read successfully, so an inventory poll sees no change and sends nothing, rather than
telling the bot `{active, []}`. An `Error` from Heimdall's own chat pipeline inside the
hook is logged as Heimdall's, and does not mark ChatControl broken.

**Reloads fail closed.** A plugin manager (PlugMan, ServerUtils) can unload ChatControl and load a
fresh copy in a new class loader, and the hook is bound to the old one. So once anything has been
resolved, a disabled cached instance makes the integration ask Bukkit again on every call. ChatControl
gone, or back as a different instance, is `broken` with a reason that says to restart the server. The
same instance switched off in place is `none`: it is not routing chat, and it is still the same
classes when it is switched back on.

**The wire (`chatchannels@1`, a build capability declared alongside `bridge@1`, like `status@1`):**

| Direction | Shape |
|---|---|
| `bridge.chat` line | optional `channel` string, present only for a channel line; omitted, never `null` or `""`, otherwise |
| `bridge.discord` message | optional `channel` string |
| `config.push` bridge settings | `chatChannels`: array of channel names this server relays; absent means empty |
| `bridge.channels` (new, plugin to bot) | `{"state": "none" \| "active" \| "broken", "channels": [names]}` |

`bridge.channels` is sent on the first flush after enable, on the first flush after every reconnect
(a frame sent into a dying socket is lost silently, so the bot is assumed to know nothing after one),
and whenever the state or the channel list changes, polled every five seconds from the existing
one-second flush. Never otherwise.

**The integration is only ever read from that flush.** Reading it can reach Bukkit's `getPlugin`,
which is synchronized on the plugin manager, and the server holds that monitor while disabling
plugins, which tears the tunnel down. So nothing that can run under another lock reads it: the tunnel's
mode listener (called while the negotiator holds its own monitor) and `enable` (which can run under
the module manager's lock) only *request* a report, and the flush on `heimdall-sched`, holding nothing,
makes it. The bridge's own inventory lock is taken by that report alone, never while reading the
integration, and "forget what the bot was told" is a lock-free flag the next report applies, so no
thread ever waits on that lock. A stamp taken before each read keeps an older read from being sent
after a newer one, including a newer read that found nothing changed. On the Bukkit side the
integration likewise loads ChatControl's classes and registers its hook without holding its own lock.
The hook is registered once, by whichever thread claims it; another thread that asks meanwhile waits
up to two seconds for it rather than answering `none` for a ChatControl that may already be routing
channels, and a longer stall fails closed for that call only (nothing routed or broadcast, the chat
line dropped).

**Both directions fail closed.** Outbound, a channel line is relayed only if its channel is in
`chatChannels` (case-insensitive); an absent or empty setting relays no channel lines at all, so a
missing config means silence, never a staff channel in Discord. Inbound, a message naming a channel is
shown only to that channel's members, and dropped if the hook is not `active` or the channel is not
known here; a message naming no channel is shown to everybody only when the state is `none`, and is
dropped on an `active` or `broken` server, because "everybody" is not an audience anybody picked on a
channelled server. Drops are counted in the debug line, never described.

**Known limits, named.**

- On Paper the untagged relay sends the text as the legacy event left it. Reading the
  `AsyncChatEvent` component is avoided: Heimdall's relocated Adventure cannot name the server's
  `Component` type directly. It would be achievable by reflection, through the server's own
  serializer loaded by a class name built at runtime, but that is a second version-sensitive
  reflective path for one case, so it is not taken. A ChatControl rule that *rewrites* a word in
  the component (rather than blocking the line) is therefore not seen. Blocking, muting,
  private-message auto-mode and shadow-blocking are all seen, through the cancelled flag and the
  viewers.
- On Paper with ChatControl installed and listeners on the sync `PlayerChatEvent`, Paper runs that
  event on the main thread between the two async ones and the chat thread waits for it. If the main
  thread stalls for longer than the five-second park expiry, the parked line has expired when
  `AsyncChatEvent` finally fires, and it is dropped unrelayed (fails closed).
- On Paper with ChatControl installed, a synthetic `AsyncPlayerChatEvent` that another plugin
  fires on its own is not relayed untagged: no `AsyncChatEvent` follows it, so its parked line is
  discarded when the thread is next touched (it expires after a few seconds, the next line's
  `LOWEST` replaces it, and disable clears the main thread's).
- The shadow-block check is a heuristic on audience size, and drops a legitimate line nobody else
  could see.
- A reloaded ChatControl pauses relay until the server restarts, rather than re-hooking into the new
  class loader.

### D86 - an item shown in chat relays as `[Name]` with a tooltip image, and nothing is stored

**New in 3.1.**

**Before:** a player using ChatControl's `[item]` relayed as the raw MiniMessage ChatControl wrote
into the line, a `<hover:show_item:...>` tag carrying every item component as SNBT, so Discord
showed a wall of markup instead of `[Spoon]`.
**Now:** each well-formed item hover in a relayed line, with the text it decorates, becomes the plain
`[Name]` the players saw, and on a Bukkit backend the line also carries a rendered tooltip card (the
item's icon to the left of its tooltip box) as a PNG. The bot posts the images with the line.

**This is the one sanctioned edit to a relayed line.** D82 still holds for everything else: a line
with no item hover goes on the wire byte for byte, and only the hover tag and its decorated text are
replaced. A tag that does not tokenise or does not describe an item is left exactly as it was, so
the failure mode is today's behaviour, never a mangled line. The rewrite happens whether or not an
image is produced, and on every platform: a proxy has no items but can still see a forwarded hover.

**The input, as captured on Third Place (Paper 1.21.5+, ChatControl 12.2.18):**
`show_item:<id>[:<count>][:<key>:<value>]*`, keys without `minecraft:`, values SNBT quoted with `'`
or `"` (backslash escapes) or bare, the closing `</hover>` omitted when the hover runs to the end of
the line, and possibly several hovers per line. The legacy single-holder form
`show_item:<id>:<count>:"{nbt}"` (Paper 1.16.5 to 1.20.4, and below 1.16) and the bare forms are
accepted too; pre-1.21.5 text components are JSON strings and are read as such. Plain Spigot 1.16+
writes no hover, and nothing changes there. Both captures are test fixtures, verbatim.

**Parsed here, not by Adventure.** The shaded Adventure is 4.13.1, which predates data components.
Core gains `com.heimdall.core.items`: a MiniMessage-rules tokenizer for the tag (`HoverTags`), a
Java 8 SNBT reader that also accepts JSON (`Snbt`), and a version-neutral `ChatItem` (name, item
name, lore, enchantments including custom namespaced ones, damage and max damage, unbreakable,
hidden components from `tooltip_display`, `show_in_tooltip:false` or `HideFlags`, custom model data
in the 1.21.4 four-list shape, item model, rarity, glint override, dye and potion colours). It is
platform-free and never logs a name or a lore line.

**The rewrite runs inline on the chat thread, so it is bounded in work, not only in shape.** A
translation whose format repeats its argument (`%1$s%1$s...`) nested a few levels deep multiplies at
every level: a 543-character custom name built that way expanded without limit. Every intermediate
string (each argument's text, each format's result) is capped at 1024 characters, and each component
read has budgets of nodes visited and characters produced, after which the rest is dropped: one for
the line and a separate one shared by every translation argument, so a wide fan-out of arguments
cannot spend the line's share and leave an empty name. A tokenised hover that is not `show_item` is
skipped whole, so an item quoted inside a `show_text` argument is not taken for a tag. Anything that
still goes wrong in the rewrite or while attaching images, an `Error` included, is caught and the
line relays (verbatim, or as `[Name]` text if the rewrite had finished). Nothing is rethrown:
`ChatPipeline` catches only `RuntimeException` around an observer, so an `Error` let out would skip
every observer after the bridge. One warning a minute names the throwable's class, never its
message.

**Drawn on the backend only, behind `Integrations.itemImages()`.** A default method answering
`ItemImages.NONE`, like `chatChannels()` in D85, so both proxies need no change. The Bukkit family
answers with `BukkitItemImages`:

- **Vanilla assets are fetched, never shipped.** The client jar for the server's version (or the
  nearest older release in Mojang's manifest; year versions like `26.1` included) is downloaded from
  Mojang's piston servers, its version document checked against the manifest's SHA-1, the jar
  against the version document's SHA-1 and size, and only fonts, item and block textures, models,
  item definitions, the glint texture, the tooltip sprites and `en_us` are extracted into
  `plugins/Heimdall/cache/assets/<version>/`. Extraction goes to a staging directory, a marker file
  holding the jar's SHA-1 is written last, and the directory is renamed into place; a directory
  without the marker is a crash mid-extraction and is deleted, never read. The jar is deleted. Every
  read and the extraction are size-capped, and entry names cannot escape the cache. A manifest entry
  without a SHA-1 fails closed. Temporary files carry a per-instance id, and only ones older than ten
  minutes are swept, so two servers on one folder never delete each other's downloads. Once a
  version's cache is in place, complete caches of other versions are deleted, except any used in the
  last 24 hours: each prepare (every six hours) marks its own cache in use, so two servers on
  different versions sharing one plugin folder keep each other's. A server idle for more than a day
  can lose its cache to a sibling and fetches it again on its next prepare. Every transfer has
  connect and read timeouts plus a wall-clock cap (two minutes for a document, five for a download),
  and a redirect from https to http is refused. Log lines name the exception class and the host,
  never a full URL (a pack URL can carry a token).
- **Resource packs, in the order they win:** the operator's folder (`pack-folder`, default
  `plugins/Heimdall/item-images/packs/`), the `server.properties` pack (downloaded and checked against
  `resource-pack-sha1` when set), ItemsAdder's `output/generated.zip` (or `output_uncompressed/` when
  the zip is protected), Nexo's and Oraxen's built packs, then vanilla. Zips are read through their
  central directory; `pack.mcmeta` overlays apply for the running pack format (read from the client
  jar's `version.json`). Discovery is re-run at most every ten seconds and the stack rebuilt only
  when a file's size or modification time changed. A zip is never opened where it lies: ItemsAdder,
  Nexo and Oraxen rewrite theirs, and an open handle (a lock, on Windows) would be in their way, so
  each is copied into `cache/packs/open/` once per change, on the asset thread, and the copy is
  opened. A pack whose copy is not ready yet, or failed (retried a minute later), is left out of the
  stack and of its fingerprint, so the rescan after the copy rebuilds it; unused copies are deleted
  on the next rebuild. The server pack is the cache's own file and is opened in place, so each
  fetch lands under a new name (`server-<url key>-<content hash>.zip`) instead of replacing the file
  a stack may hold open (Windows forbids that); the superseded file is deleted after the stack has
  switched, and any file younger than ten minutes is left for the fetch that may have just written
  it. A server pack with no `resource-pack-sha1` is re-fetched once its copy
  is a day old; a failed fetch is retried after ten minutes, and the previous copy stays in use.
- **Models resolve the way the client does:** `item_model`, then `items/<id>.json` evaluated against
  custom model data (`range_dispatch`, `select`, `condition`, `composite`, tints), then the
  pre-1.21.4 `overrides`; parent chains and texture variables are followed with caps. Flat sprites
  are layered; element models are projected through their GUI display transform (blocks come out
  isometric); `minecraft:special` and unresolvable models use the particle texture or a neutral
  placeholder. Player skins are never fetched.
- **The card:** bitmap glyphs from the client's own fonts (no system fonts; a built-in 5x7 ASCII set
  when no assets are present), 1.21.2+ metrics and text shadow, the nine-sliced tooltip sprites where
  the assets have them and the classic gradient otherwise, vanilla line order (name in rarity
  colour, enchantments, lore, Unbreakable) plus a `Durability: x / y` line for any damageable item
  that is not unbreakable. That last line is a product choice (Adam's): the registry id and component
  count lines of advanced tooltips are not drawn. Defaults the hover does not carry (max durability,
  rarity, the type's English name) come from the server's `Material`, a reflective
  `ItemType#getItemRarity()` on 1.20.5+ (else a small table), and the language data.
- **Off the chat thread, bounded:** one render thread with a queue of 16 (refused past that), a 3 s
  budget per render checked between steps, and a redraw at half scale for a card that encodes over
  256 KiB. Font files are indexed once per pack stack, outside any render's budget. A glyph keeps
  only its sheet's path and its metrics: the sheet's pixels come from the texture cache when the
  glyph is drawn, so a name drawing on many large GUI sheets stays inside that cache's budget instead
  of pinning each sheet for the stack's life. A sheet that fails is remembered, and characters no
  font has are not memoised. Textures are bounded before
  decoding (file size, then the header's dimensions), the first animation frame is copied out of its
  strip, model textures are shrunk to the icon's 32 pixels, and the texture cache is bounded at 32 MB
  of decoded pixels. The probe for `java.awt` makes an image, a `Graphics2D` and a real PNG; a JVM
  that fails it answers `available() == false` and the bridge relays text. Images are read and
  written through in-memory ImageIO streams, never ImageIO's disk cache or its global setting.
- **The render cache keeps pictures, not records.** It is keyed by the pack stack's fingerprint and a
  SHA-256 of the item's normalised model (never the text), bounded at 128 cards or 16 MB, and an
  entry lives at most ten minutes: a timer purges expired cards every minute, so they die on time on
  an idle server too, not only when the next render looks.
- **Configuration:** Local knobs, in an optional `plugins/Heimdall/item-images.yml`: `download-vanilla-assets`
  (default `true`) and `pack-folder`.

**The wire (`itemimages@1`, a build capability declared alongside `bridge@1`):**

| Where | Shape |
|---|---|
| `bridge.chat` line | optional `items: [{name, png}]`, `png` standard base64 of a PNG, at most 4 per line, each at most 512 KiB before base64; oversized and extra images dropped and counted |
| `bridge.chat` line | `msg` with every item hover replaced by `[Name]` |
| `config.push` bridge settings | `itemImages`: boolean, default `true`; off still rewrites the text |

**Gated on what the bot accepted.** A released bot closes its tunnel (WebSocket 1009) on any frame
over its payload cap, 1 MiB at the time of writing. So `items` is attached only when the bot accepted
`itemimages@1` in this connection's `identify_ack`; against any other bot nothing is drawn and the
line carries the `[Name]` text alone. `TunnelBus.peerAccepts(capability)` is the new seam (default
`false`, so an unknown bus fails closed), and it is checked twice: when the line is said, so nothing
is drawn for a bot that cannot take it, and again when the frame is encoded, so a reconnect to an
older bot in between strips the images instead of closing the socket.

**A frame budget, as well as a count.** `bridge.chat` frames are packed to at most 3 MiB of estimated
encoded size (under the new bot's 4 MiB cap, with room for the envelope): a line that would push a
frame over waits, whole, at the front of the next frame, so a line is never split and order is kept.
A single line that alone would exceed the budget loses its largest images, one at a time, until it
fits; the count is logged, the text is never touched. `FrameBatcher` gains an optional sizer for
this; the event batcher is unchanged.

**Chat keeps its order, and waits only boundedly for it.** An item line waits for its images at most
750 ms and then ships with whatever finished. Every relayed line passes through one FIFO staging
deque in front of the chat batcher: with nothing pending a line goes straight through, adding no
latency, and a line said after a pending item line waits behind it and ships after it, in the order
both were said. A line therefore waits only while an item line ahead of it is drawing, and never
longer than that line's budget, which began before it arrived. The budget timers run on the shared
`heimdall-sched` thread, so the 750 ms is plus that thread's latency: a large frame being sent or a
slow task ahead of the timer can delay it. Finishing a line is total: if attaching its images fails
in any way, an `Error` included, the line ships as its `[Name]` text in its place, so a held line can
never be left claimed but unfinished. As a belt, an item line that has waited more than twice the
budget (a timer that never ran, a finish that never came) is released as text the next time the
deque moves, with a warning counting how many. The deque holds at most 499 lines
(past that its head ships with whatever finished), one under the chat batcher's drop-oldest cap so
a forced release can never push out the very line it forces; at most eight item lines wait on renders at once,
and past that a line ships text-only, still in order. Each pending line carries the enable cycle it
was said in, and a render finishing after a disable is dropped rather than shipped into the next
cycle; enable and disable empty the deque. Join, leave and death are a separate frame family
(`bridge.event`), and their order relative to chat is not guaranteed. `prepare()` is called when the
module is enabled or reconfigured with images on, so the vanilla download happens before the first
item is shown, and never on a server that turned `itemImages` off.

**Relay-only still holds.** Nothing is stored: the images travel with the line, a held line lives
for at most the budget of the item line ahead of it, and the render cache holds pixels for ten
minutes under a hash of what was drawn, not a record of who showed what. No log line carries a name, lore or the line; counts, sizes,
versions and file names only.

**Verified against fixtures, not yet against a server.** The parser is tested on the two captures
verbatim; the asset cache against a fake Mojang (hash and size mismatches, partial caches, version
fallback); model resolution against fixture packs (the Warded Jar resolves through an
ItemsAdder-shaped `range_dispatch` on 10002); the renderer headless. No test boots a server or a
client, so pixel fidelity against the real client, real ItemsAdder/Nexo/Oraxen output and the real
Mojang endpoints are unverified until Third Place runs it.

**Known limits, named.**

- Unifont (in the asset index, not the client jar) is not fetched, and the `legacy_unicode`, `ttf`
  and `unihex` font providers are not drawn: characters outside the bitmap fonts show the built-in
  fallback or `?`.
- 3D icons use per-direction shading, no face culling or ambient occlusion, and ignore face
  `cullface`; animated textures show their first frame; the glint is a static tint.
- Pre-1.13 servers get humanised default names (their language keys are not derived from item ids),
  and a pack's own language files are only read for the `minecraft` namespace.
- Item definition properties that depend on a live player or world (`using_item`, `compass`, `time`)
  take their resting value.
- Hidden-component handling covers enchantments, stored enchantments, lore, unbreakable and the whole
  tooltip; attribute modifiers and other tooltip sections are never drawn at all.


### D87 - the plugin is a permanent shell that loads a swappable core

**New in 3.1.**

**Before:** one jar, merged into one classloader by the platform. Any update, however small, needed
a server or proxy restart, and proxies are the thing operators restart least.
**Now:** the jar the platform loads is a **shell**, and everything else is a **core** that the shell
loads into a child `URLClassLoader` and can replace while the server runs. The release is still the
single `heimdall-whitelist-<version>.jar` asset (the v2 self-updater and the bot's download card
pick exactly that file); the core travels inside it, stored at `META-INF/heimdall/heimdall-core.jar`
with its version, SHA-256 and contract recorded next to it in `META-INF/heimdall/core.properties`.

**The first hot-swap build still needs one ordinary restart** to install the shell. Every later
update whose shell contract is unchanged can then be applied live.

#### What lives where, and why

The shell holds only what has to keep its identity for the life of the process:

- the three platform entry points (`com.heimdall.shell.bukkit|velocity|bungee`), which `plugin.yml`,
  `bungee.yml` and the generated `velocity-plugin.json` now name;
- the hot-swap loader itself (`:shell-common`, package `com.heimdall.shell.hotswap`);
- the contract both halves compile against (`:shell-api`, package `com.heimdall.shell.contract`);
- the public `com.heimdall.api` SPI and the types it exposes: `Payload`, `Envelope`, `Registration`
  and `OnceRegistration`, which keep their `com.heimdall.core.*` names so the published SPI does not
  change, plus Gson under `Payload`. A third-party plugin links against these through the shell's
  loader, so a copy in a swappable core would be a different class from the one it linked against.
  `Envelope` moves too because it calls `Payload`'s package-private Gson bridge, and package-private
  access does not work across two classloaders.

The core is everything else: `:core`, the feature modules, and the three platform bindings, which
now enter through `BukkitCore`, `VelocityCore` and `BungeeCore` instead of plugin main classes.

#### How the two jars are built and checked

`:app` builds each half as its own shadow jar from its own classpath. One jar-wide relocation would
have rewritten the Velocity shell's native Adventure calls along with the core's shaded copy. The
shell relocates and bundles Gson only; the core relocates its Gson references to the same
`com.heimdall.libs.gson` names without bundling Gson, so they resolve to the shell's copy, and
bundles and relocates nv-websocket, SnakeYAML and Adventure as before.

Three checks run on every build:

- `verifyShadowJar`: the release jar's bytecode levels, relocations and descriptors, as before. The
  Java 17 exemption moves to `com/heimdall/shell/velocity/`.
- `verifyCoreJar`: the same bytecode, relocation and logging-facade checks on the core, whose Java 17
  exemption stays at `com/heimdall/platform/velocity/`.
- `verifyJarSplit`: the shell carries only shell classes, the core carries none of them, no class
  is in both, and the nested core is byte-identical to the core this build produced. Parent-first
  loading makes a class present in both always resolve from the shell, so without this check a
  duplicated class would silently never be upgraded by any swap.

#### The contract version

`ShellContract.VERSION` is a compile-time integer. A core returns it from `contractVersion()`, and
javac inlines it, so the value is the one the core was built against. The core manifest and
`core.properties` carry it too, so the updater can decide without loading a class. **Bump it** when
anything in `:shell-api` or `:api` changes in a way an older shell could not serve.

One change was made without a bump: `ShellContext.stageRelease` gained its `expectedSha256`
parameter while the shell was still unreleased. No released tag contains the shell, so no installed
shell can meet a core built against the old signature, and contract 1 is defined as the signature
that ships. Once a shell has shipped, a change like that needs a bump.

#### At server start

The shell reads the core out of the jar the platform loaded (through a fresh `JarFile`, never the
shell's own classloader), checks it against the recorded hash, writes it to
`plugins/Heimdall/core/heimdall-core-<version>-<sha12>.jar` (Velocity: `plugins/heimdall/core/`),
and loads it. Core files are content-addressed so a write never touches a jar a live classloader has
open, which on Windows would fail outright.

**A core that cannot be read, loaded or started falls back to the last one that ran** (new after
3.1.0). `core/last-good.properties` names the cores that actually started here, by file and SHA-256:
the installed core after a successful boot, plus a core swapped in live since, two at most. The shell
starts the newest that is still the recorded file, was built for this shell's contract and is not the
core that just failed, and tells the console and online admins. It hands that core the failed version
under `ShellContract.HANDOFF_FAILED_BOOT_CORE`, so the automatic updater records it as failed (D94)
and admins who join later are told. The installed jar is left alone, so every restart tries it again.
Older cores are deleted only after the installed one has started. The key needed no contract bump: a
core that does not know it ignores it.

With no core to fall back to, the shell runs on with none and logins are refused. That is always the
case when the release changed the contract, since no earlier core fits the new shell, so all three
installers keep the plugin jar they replace as `backup/previous.jar` and the shell names its path.

At server stop the shell stops the core but deliberately does not close its classloader: a callback
still finishing on a library thread would otherwise become a `NoClassDefFoundError` trace in the
shutdown log. Shutdown never waits unboundedly: if a swap is in progress it waits up to 20 seconds
for it, then interrupts the swap thread and gives it 2 more, and after that stops without stopping
the core, so a core whose start or stop hangs cannot hold the server's own shutdown. The swap and
timer threads are daemons, and shutdown waits on no executor and closes no classloader.

#### The swap

`/hd swap` (`/hdp swap` on a proxy) applies a core staged at `plugins/Heimdall/core/staged.jar`
(Velocity: `plugins/heimdall/core/staged.jar`), which may be a bare core jar or a whole release jar.
The updater uses the same machinery. Every swap runs on the shell's own `heimdall-swap` thread,
never a server thread, because stopping a core waits for its executors to drain. In order:

1. **Load the new core** into a fresh classloader while the old one keeps running. A jar that cannot
   be read, was built for another contract, or whose entry point will not construct is refused here,
   and nothing about the running server has changed.
2. **Take the login gate away, then stop the old core.** New logins from here wait for the next
   core instead of reaching one that is about to stop. A login that was already handed the old
   core's gate holds a *lease*, counted from the moment it got the gate rather than when it starts
   deciding, and the swap waits up to 5 seconds for every lease to come back. That is shorter than
   a login's bot-call budget, so it is a bound, not a promise that every decision finishes: a lease
   still out when the wait ends is **voided**, and whatever the old core then decides for that
   login, the shell refuses it with *"Server is updating, try again in a moment"*. The guarantee is
   therefore that no login is admitted by a core that has been stopped (not that no decision ever
   runs against a half torn down core): a slow bot call that ends in the API-fallback "allow" after
   the drain gave up is refused, not admitted. Stopping a core outside a swap (one that failed while
   starting, or at shutdown) voids its leases the same way. Then the old core stops with
   `ShellContext.isSwapping()` true so it hands state over, the shell closes anything the core left
   tracked, newest first, and sweeps the platform for anything still pointing into the old
   classloader.
3. **Start the new core** with the old one's handoff.
4. **If that throws, roll back**: unwind what the new core half-built, then start the old core
   again from its jar in a *fresh* classloader (never by restarting the old instance, whose statics
   have already been torn down). If the rollback fails too, no core is running; see the login gate
   below for what that means.
5. **Close the old classloader after 30 seconds**, not at once. Closing it makes every class it has
   not loaded yet unloadable, and old-core work already in flight (a scheduled task, a socket
   callback) can still be finishing.

The swap is reported to whoever asked (console, player or dashboard) and always to the console. A
failed swap says which core is running afterwards. Immediately before a core jar is loaded, its
SHA-256 is computed again and compared with the one it was described with, so a file replaced on
disk between the check and the load is refused rather than run.

#### Updates go in live when they can, and only when they are verified

`/hd update` (`/hdp update`) and a dashboard-triggered update work as before, and then do more:

1. **The release is always installed for the next restart**, exactly as before: into
   `plugins/update/` on the Bukkit family, over the running jar (or into the data directory on
   Windows) on the proxies. A core swapped in live is a property of the running process only, so
   this is what makes the update survive a restart.
2. **The download is checked against the SHA-256 the bot reports** from GitHub's asset digest
   (`sha256` on `GET plugin/latest`, 64 lowercase hex characters). The hash is computed as the body
   streams in and compared before the `.part` file is moved anywhere. A mismatch is a refusal that
   installs nothing; a malformed hash is refused before a byte is fetched.
3. **It is swapped in live** only if the release had a hash and matched it, the jar's embedded core
   matches the hash the build recorded next to it, and that core was built for this shell's
   contract. The installed jar is hashed **again** when the shell stages it, against the same
   release hash, so a jar replaced after the download is refused. The swap is requested before the
   command answers (or the dashboard frame is replied to), so the answer can say truthfully whether
   it was accepted: *"Swapping it in now"* only when the shell accepted it, otherwise that the swap
   could not start and the update applies on the next restart. The shell holds an accepted swap back
   for `ShellContract.SWAP_SETTLE_MS` (one second) so that answer goes out before the swap stops the
   core giving it, then reports the outcome to the same sender, and always to the console.

**A release with no hash is never swapped in live.** A live swap runs the downloaded code at once,
and nothing can vouch for a jar without one, so it is installed for the next restart only, and the
message says why. **A release whose shell contract changed cannot be swapped in live either**: it is
installed for the next restart, and the message names both contract numbers.

**Downloads are pinned to one repository's releases.** Since a download can now be running within
seconds, the host allowlist (`github.com`, `githubusercontent.com`) is no longer enough: GitHub
serves every repository, and the hash arrives in the same bot response as the URL, so a compromised
bot or a poisoned release cache could name any repository's asset with a matching hash. A download
must now **start** at `https://github.com/Bifrostdotgg/heimdall-minecraft/releases/download/` (the
path normalised first; `..`, percent-escapes, a query or a fragment are refused), and every
**redirect** may only go to GitHub's asset host (`*.githubusercontent.com`). Anything else is refused
before a connection is opened. An operator running a fork can pin their own repository instead with
`updatesReleaseRepo: owner/name` in `bootstrap.yml`; the key is written out only when it differs from
the official repository, a malformed value refuses every download, and it is read when a core
starts (at boot, or after a swap). On the proxies, a refused download (host, repository, malformed
or mismatched hash) is never retried into the data directory; only a jar that genuinely could not
be replaced is.

**The stronger follow-up is not in this change:** a signature over each release, checked against a
public key built into the shell. Pinning narrows who can supply a jar to whoever can publish a
release in the pinned repository; a signature would narrow it to whoever holds the signing key,
independent of GitHub and of the bot.

`/hd status` now shows the running core's version and the first twelve characters of its SHA-256,
next to the shell's version: the core can change while the server runs, and two builds of one
version are only told apart by their hash. `/hd swap` is listed in `/hd` help and tab completion,
but the shell answers it before any core sees it, because it has to work with no core at all.

#### The login gate belongs to the shell, and fails closed

The login listener is the one registration that may never have a gap: a window with no listener at
all is a window in which everyone is admitted. So each platform shell registers its own permanent
login listener at enable, before any core runs, at exactly the priority the core's used to have
(`AsyncPlayerPreLoginEvent` at `LOW`, Velocity's `LoginEvent` at `PostOrder.FIRST`, BungeeCord's
`LoginEvent` at `LOW`), and a core binds its decision to it as a `LoginGate`. Then:

- **A core is running:** its gate decides, as before. Its own policy is unchanged: a bug in the
  pipeline glue still admits rather than locking the server, because that is a decision a core
  makes.
- **A core is starting or a swap is running:** the login waits up to five seconds for the next
  core's gate, then is refused with *"Server is updating, try again in a moment"*. Every platform's
  own login timeout is far longer, so the wait never costs a connection by itself.
- **No core is running** (neither the installed core nor an earlier one could start, or a swap and
  its rollback both failed): every login is refused at once with *"This server cannot check logins right now. Please try again
  later."*, until a core runs again. Entering this state is an error on the console and a message
  to every online player holding `heimdall.admin`, because from here somebody has to act: stage a
  good core and run `/hd swap`, or restart.

**This is a deliberate change from the old failure mode.** Before, a Heimdall that failed to enable
left a server with no login listener, which admitted everybody. Now a server whose Heimdall cannot
run refuses logins instead. A whitelist that silently stops whitelisting is the worse failure, and
the operator is told immediately either way. The order at enable is what makes this hold: the
login listener is registered **first**, before the shell host is built or any relay installed, and
everything after it runs inside `ShellHost.enable`, which sets the gate to "no core" if any of it
throws. Only a failure to register the listener itself leaves a server with no Heimdall at all, and
that is logged as severe.

A gate that throws while deciding (a classloader closed under it) refuses that login the same way:
no core decided, so it is not admitted.

On BungeeCord the shell also owns the event's *intent*. An intent can only be registered during
dispatch, a login can arrive while no core exists, and nothing in BungeeCord ever times an intent
out (D75), so the shell registers it, runs the decision on its own small pool of daemon threads
that no swap touches, and completes it exactly once in a `finally`. Before the split the decision
ran on the core's `heimdall-io`, which a swap shuts down: a decision queued behind that drain would
have been dropped with its intent never completed. A login that arrives while that pool's queue is
full is refused with *"This server is busy checking logins"*, not the updating message, because no
update is involved.

#### Every registration is tracked, because a swap disables nothing

Before the split, "the plugin is disabled" cleaned up whatever the plugin had registered. A swap
disables no plugin, and calling `unregisterAll(plugin)`, `cancelTasks(plugin)` or
`unregisterListeners(plugin)` would take the shell's own registrations with it. So:

- **Each core generation tracks everything it registers** (`CoreRegistrations` in
  `:platform-common`): listeners, delayed tasks (until they run), command bindings, the tunnel
  binding. Its own `disable()` closes them newest first, before the runtime behind them stops, and
  the shell closes anything still tracked after `stop()` returns, so a forgotten registration cannot
  outlive its generation. Teardown never stops early, is idempotent, and a context that has been
  retired closes anything offered to it on arrival.
- **Commands are shell-owned relays.** The platform only ever holds a shell object for a Heimdall
  command, and a core supplies the code behind it (`CommandBinding`). Every `plugin.yml` command
  gets a permanent relay at enable (Bukkit can never unregister those, so a core executor there
  would pin its classloader forever); the admin verbs are permanent on the proxies too, so
  `/hd swap` works with no core; anything else is registered on first bind. Outside a swap, unbinding
  a runtime command still removes it, so a module that is switched off gives its verb back and
  LiteBans keeps `/ban`. During a swap a command never disappears: a relay with nothing bound says
  "Heimdall is updating, try again in a moment", and the ones the new core does not bind again are
  removed when the swap ends. `BukkitCommandMap` moved into the shell for this reason.
- **Velocity listeners are functional handlers**, registered with
  `register(plugin, Class, PostOrder, EventHandler)` and removed by identity. Annotated listener
  objects go through a Velocity method-handle cache keyed strongly by `Method`, which would pin an
  old core until some later registration happened to evict it.
- **The ChatControl channel hook** is unregistered when its generation stops; before, only a plugin
  disable removed it.
- **Bukkit listeners stay package-private and final**: Paper 1.16 caches a generated executor in a
  static map only for a public listener with a public handler, and that entry would pin a core.

**The post-swap sweep** is the backstop. On Bukkit it walks the plugin's registered listeners,
services and pending tasks; on BungeeCord it reads the plugin manager's per-plugin listener and
command maps reflectively; on both it unregisters anything whose class came from the old core's
classloader. This is not hypothetical: adventure-platform-bukkit's `BukkitAudiences.close()` never
unregisters the join and quit listener it registers (verified in the 4.3.4 bytecode), so without
the sweep every swap would leave one firing into a stopped core. Velocity offers no way to
enumerate a plugin's registrations, so there the tracked teardown is the whole mechanism.

#### The public tunnel survives a swap

`HeimdallTunnel`, as found through `HeimdallTunnelProvider` or Bukkit's `ServicesManager`, is now
the shell's (`ShellTunnel`), published once and never replaced. It forwards to whichever core is
running (`TunnelBackend`), and third-party `on(...)` subscriptions live in the shell, so a plugin
that cached the tunnel or subscribed to a message type needs to do nothing across a swap.

**The tunnel itself reconnects.** The old core closes its socket and the new one opens a fresh
connection, which takes a few seconds. In that window the public tunnel reports itself disconnected,
drops publishes and fails requests fast, exactly as during an ordinary reconnect, and **chat
bridged to or from Discord in that window is not relayed**. Nothing is queued to replay it, for the
same reason nothing is queued during a reconnect: the bot is the source of truth and clients
re-sync when they come back.

#### State that crosses a swap

Almost all of Heimdall's state is either on disk (the whitelist mirror, the punishment store, the
cached config), which the new core reads back exactly as at a restart, or comes from the bot on
reconnect. The rest is handed over as plain JDK values only (strings, booleans, `Integer`, `Long`,
`Double`, and lists and string-keyed maps of those), validated by `Handoff` when the old core hands
it over, so nothing in the handoff can keep the old classloader alive. Today that is the
`/linkdiscord` cooldowns: a swap is something an operator can do at any time, and one that reset
every window would hand players a fresh allowance, as v2's reload did.

#### How it is tested

- **Real classloaders, real jars.** `:shell-common` builds a set of fixture core jars from their own
  source set, kept off the test classpath, and `ShellHostTest` drives the shell against them through
  `CoreLoader` exactly as production does: boot from a release-shaped jar, swap with handoff,
  commands surviving a swap without the platform command ever being unregistered, the old loader
  closing after the grace period, rollback into a fresh loader, a failed rollback leaving no core
  (logins refused, admins alerted), a boot failure failing closed, the sweep removing what a leaky
  core left on the platform, and contract and self-contradiction refusals. Also: staging re-hashes a
  release and refuses a missing or wrong hash, a core changed on disk after its check is refused
  before it loads, a core-requested swap waits out the settle delay, a swap waits for an in-flight
  login and holds new ones for the next core, a swap from no core holds logins rather than refusing
  them, an enable that throws leaves logins refused, and the shell's `swap` verb is refused without
  `heimdall.admin`.
- **The pieces**: `RelayTableTest`, `LoginGateHolderTest` (hold then deny, released early when no
  core is coming, no-core deny; leases counted from the hand-out, including a swap that drains
  between the hand-out and the decision, a decision outliving the drain voided, a retired
  generation's leases voided), `RegistrationsTest` (order, never
  stopping early, idempotence), `HandoffTest`, `CoreArchiveTest`, `ShellTunnelTest`,
  `CoreRegistrationsTest`, `BungeeLoginGateTest` against BungeeCord's real `AsyncEvent` intents, and
  `BukkitLoginGateTest` and `VelocityLoginGateTest` against the real login events (a bound gate
  decides, a throwing gate refuses, an already-refused login is skipped, no core refuses, mid-swap
  holds for the next core, and an "allow" that outlives a swap's drain is refused). `ShellHostTest`
  also covers a login still out when a swap's drain gives up, shutdown voiding a held lease,
  shutdown's bounded wait on a hung swap, a throwing progress listener, and a swap cancelled during
  its settle delay being logged as a cancellation rather than a failure. `BukkitSweepTest` runs the
  sweep on Bukkit's real `HandlerList`. `BukkitListenerShapeTest` fails the build on a public Bukkit
  listener class in the core.
- **The updater**: `UpdateDownloaderTest` (hash match, mismatch leaving the old jar untouched,
  malformed refused before any fetch, none, and the repository pin: other repositories, dot-dot and
  encoded escapes, redirects off the asset host, a fork's opt-in, a malformed pin),
  `UpdateServiceTest` (verified and swappable, no hash, contract change, failed install, a refused
  swap reported as restart-only), `RemoteUpdateHandlerTest` (the reply says whether the swap was
  accepted), `BootstrapStoreTest` (the pin round-trips and the official default is never written),
  `UpdateWiringTest` (the wired downloader uses the configured repository),
  and `VelocityUpdateInstallerTest` and `BungeeUpdateInstallerTest` (a refused download is not
  retried into the data directory; a jar that cannot be replaced still is).
- **The artifact**: `ReleaseJarTest` extracts the core from the built release jar, checks its hash,
  and constructs its entry point in a child classloader; `verifyJarSplit` also checks that every
  shell-side class the core refers to (relocated Gson, the contract, the API types) is in the shell.
- **On real servers**: the connected smoke's `paper-swap`, `velocity-swap` and `bungee-swap` rows
  swap to a second core build over the tunnel and assert the reconnect and a command answered by the
  new core (see `smoke/README.md`).

#### Limits, and what an operator sees

- **One restart to install.** The first release with the shell needs an ordinary restart; so does
  any release that bumps `ShellContract.VERSION`, which the updater says when it installs one.
- **A swap pauses the bot link for a few seconds.** Bridge chat in that window is not relayed in
  either direction, the public tunnel reports itself disconnected, and logins wait (up to five
  seconds) for the new core.
- **A live swap does not persist on its own.** A restart loads the core inside the installed jar.
  The updater keeps the two in step by always installing the jar for the restart as well; a core an
  operator stages by hand and swaps in with `/hd swap` is replaced by the installed jar's on the next
  restart.
- **Old core files** stay in `plugins/Heimdall/core/` until the next start prunes them, because a
  classloader can hold its jar open (on Windows, undeletably) until it is closed.
- **Residual leaks the design accepts.** A retired core's classloader can be kept alive past its
  grace period by something outside Heimdall's control: a third-party plugin holding an object from
  it, Velocity's own method-handle cache if a future change ever registers an annotated listener, a
  `ThreadLocal` value parked on a Paper chat thread by a line that was mid-flight during the swap
  (released at that thread's next chat line), or a `java.util.logging` or log4j reference in a
  library. Each costs memory, not correctness, and is bounded by the number of swaps between
  restarts.
- **Thread placement.** A swap stops and starts cores on the shell's swap thread, so a new core
  registers its listeners and runtime commands off the main thread. Heimdall already did the latter
  whenever a config push enabled a module; on Folia, whose command map is a plain map read by region
  threads, a swap that adds or removes a runtime command name is a small new exposure. Swaps that
  keep the same commands do not touch the map at all.
- **The core skips the server's bytecode rewriting.** A core loaded by the shell is not seen by
  CraftBukkit's legacy-plugin rewriting or Paper's plugin remapping. Nothing in the core needs
  either today (no `Material`, reflective NMS names are the same under both mappings); a change that
  starts to will need to be made safe for this first.

### D88 - a vanished player's join, leave and death are not relayed, and vanish toggles are a setting

**New in 3.1.**

**Before:** the bridge relayed every join, leave and death it was told about (subject only to
`relayEvents`, D83). Nothing anywhere in the plugin knew that vanish plugins exist, so a staff member
joining or leaving vanished produced "X joined the server" in Discord while nobody in game saw a
thing. Reported from Third Place: "#ingame-chat says when we join/leave in vanish now".
**Now:** a vanished player's join, leave and death are never posted by an instance that can see the
vanish; mid-session vanish and reappear post nothing unless the new per-server setting
`announceVanishToggles` is on, and then only from a backend.

#### Every relaying instance has to be able to see the vanish

`relayEvents` defaults on for every role, so a proxy announces joins too, and it sees a join before
any backend does. The bot keeps whichever copy of an event reaches it first (its best-effort ~1 s
duplicate drop, D83), so a fix on the backends alone still leaks through the proxy. Each instance
therefore asks its own vanish source: PremiumVanish on all three platforms, and on Bukkit backends
also the `vanished` metadata convention.

The consequence an operator has to know: **an instance can only suppress what it can see.** A proxy
relaying events must run PremiumVanish itself (its proxy half), or have `relayEvents` off. With
PremiumVanish only on the backends, the proxy relays the join at login exactly as before. Metadata-only
vanish plugins (EssentialsX, CMI) exist only on backends, so a network using one of those must have
`relayEvents` off on the proxy.

#### Where it lives

- **Core** gains a small seam, `Vanish` and `VanishListener`, reached through
  `Integrations.vanish()`. A default method answering `Vanish.NONE` ("nobody is hidden, nothing
  toggles, nothing waits"), exactly like `chatChannels()` (D85) and `itemImages()` (D86). Core stays
  platform-free; how long a join waits is the platform's answer (`joinWaitMillis`), so the bridge
  never learns what a backend is.
- **`:platform-common`** has `VanishSupport`, the platform-neutral half: lazy resolution retried while
  PremiumVanish is missing (at most every five seconds since D92; no load-order guarantee, as for
  LuckPerms; a bootstrap `prepare()` that runs first is a miss, never a failure), following a
  disable or reload, the join wait, containment, the toggle listener list, and teardown. Written
  once so the three platforms cannot drift.
- **Each platform** supplies only the reflection: `BukkitVanish` (`VanishAPI.isInvisible(Player)`,
  `isInvisibleOffline(UUID)` once the player has gone, the `PostPlayerHideEvent` /
  `PostPlayerShowEvent` / `PlayerAutoVanishOnJoinEvent` events, falling back to the pre-change
  `PlayerHideEvent` / `PlayerShowEvent`; SuperVanish ships the same API and is found too),
  `VelocityVanish` (`VelocityVanishAPI.isInvisible`, `getAllInvisiblePlayers()` once gone,
  `VelocityPlayerHideEvent` / `VelocityPlayerShowEvent` and the backend connection as functional
  handlers) and `BungeeVanish` (the same on `BungeeVanishAPI`).
- **The bridge** owns the rules, below. It asks the seam; it knows nothing about PremiumVanish.

**Every event class is optional.** PremiumVanish shipped its query API long before some of its
events: `VelocityVanishAPI` arrived in 2.9.0 (November 2023), the Velocity events only in March 2025.
The queries are what keep vanished joins out, so a release without an event costs only that kind of
mid-session toggle, with one warning, and never the integration.

Everything is reflective through PremiumVanish's own class loader, as ChatControl's hook is (D85),
and nothing of PremiumVanish's is shipped: its API jar must never be (its classes complain loudly
when another plugin loads them). **One exception, forced by BungeeCord:** its event bus finds a
handler by the declared parameter type of an `@EventHandler` method and dispatches on the event's
exact class, so there is no way to register for an event class known only by name.
`BungeeVanishListener` therefore compiles against two stand-ins under PremiumVanish's real names, in
a `vanishApi` source set that is `compileOnly` and never shipped (`verifyCoreJar` would refuse a
class outside `com/heimdall/` if it were), and it is only loaded once PremiumVanish and its events
have been found. It checks that the names it linked against are PremiumVanish's own classes, so a
copy shaded by another plugin is reported rather than silently never firing.

The hooks are core code registered on the platform, so they are tracked through `CoreRegistrations`
like everything else a generation registers (D87): a hot swap takes them off whether or not the
platform's `close()` ran, and one registered after the generation was retired is closed on arrival.
Nothing is in the shell.

#### The rules, per session

The bridge keeps a small record per player from join to quit, because the rules are about the
session rather than the moment:

- **Vanished at the join, or hidden by a toggle seen just before it** (PremiumVanish's auto-vanish
  fires inside the join event, ahead of the session notification): the join is not posted, and the
  session is *quiet*.
- **A quiet session posts no leave and no death**, even if the player has reappeared by the time
  they go. Discord never shows a leave without a join. A death of a quiet but visible player (joined
  vanished, reappeared silently) is not posted either, for the same reason: Discord has not been told
  they are here. A quiet session's leave does not ask the vanish plugin at all, since on a proxy the
  offline lookup can be a database query.
- **Vanished at the leave or the death** (checked again then, with the offline lookups where the
  online one is unreliable): not posted. A player who joined visibly and vanished without the
  setting on therefore gets a join and no leave in Discord. That is the accepted cost of never
  posting a vanished player's leave; the alternative publishes when a hidden staff member really
  left.

#### The deferred join, anchored where the answer comes from

PremiumVanish can mark a player after the platform's join event, and when depends on the platform:

- **A backend** marks an auto-vanished player inside the join itself. The join waits
  `VanishSupport.JOIN_SETTLE_MS` (1.5 s) from the join, re-checking every 250 ms, as margin.
- **A proxy** only learns a player's state once they have reached a backend and that backend (by
  plugin messaging, or the shared database) has told it, which often takes longer than 1.5 s from
  `PostLoginEvent`. So the window runs from the player's **first backend connection** in the
  session (Velocity `ServerPostConnectEvent`, falling back to `ServerConnectedEvent` on a Velocity
  without it; BungeeCord `ServerConnectedEvent`).
- **Until that connection, a proxy join is not decided at all** (`Vanish.awaitingBackend`), and is
  re-checked once a second. A staff member can sit in an auth limbo (LimboAuth, LibreLogin's virtual
  server) or a slow modded handshake for as long as they like, and an earlier fixed cap of 10 s
  announced exactly them. **A player who leaves without ever reaching a backend gets nothing posted,
  neither the join nor the leave**: nobody in game saw them. The pending session is the bridge's
  existing per-player record with one re-check scheduled at a time, so a long limbo holds one record
  and one timer, never a growing set.
- **"Awaiting a backend" belongs to the player, not to the hook.** A player is marked awaiting when
  they log in while the hook is live, and stops only at their first backend connection. The hook
  coming off never clears it: a swap's teardown takes the hook off before the modules stop (so a
  re-check can run in between), and so does `close()` and the integration breaking. Clearing it
  there would let the next re-check fall through to a cap and announce a staff member still sitting
  in limbo, on every swap and every proxy shutdown. A join whose last re-check is refused (the
  scheduler shutting down) is decided quiet.
- **The cap survives only for players the hook never saw log in**: a proxy whose backend hook could
  not be registered at all (a registration that fails part-way turns the uncapped wait back off), or
  a login after the integration broke. With no listener it can never see the connection, so it
  decides at `PROXY_JOIN_CAP_MS` (10 s) from the join, posting as visible unless it knows otherwise.
- **A quit that overtakes its join** (`heimdall-io` does not order the two; a plugin kicking at
  `PostLoginEvent`, or an instant drop, can do it) posts no leave while the player is still awaiting
  a backend, and the join that arrives afterwards is dropped at its first re-check, because the
  player is no longer online. Nothing is re-checked for ever, and nothing holds the player.
- **A hot swap seeds both halves.** When the new core's hook is registered, every online player is
  recorded from their current server: on one, as connected; on none (an auth limbo), as awaiting.
  The bridge seeds an awaiting, visible player as a pending join, so the join the previous core never
  posted is posted once they reach a backend, and if they leave first, neither a join nor a leave
  is.
- **Which connection counts is keyed by session, not by time.** The proxy's login hook (Velocity
  `PostLoginEvent` at `FIRST`, BungeeCord at `LOWEST`, both ahead of the session listener) forgets the
  previous session's connection, and only the first connection after it is kept, so a server switch
  does not extend the wait and a quick rejoin cannot inherit the last session's mark, however late
  `heimdall-io` gets to the join. Nothing is cleared at disconnect: the bridge decides a quit after
  the disconnect event has run, and must still be able to tell "reached a backend and left" (post
  the join and the leave) from "never reached one" (post nothing). The memory is bounded by the
  players who left and have not returned; past 2048 entries those who are offline are dropped.

Vanished at any check, or a hide event before the decision, decides it quiet at once, and that hide
is part of the join: it never posts a leave. The join is posted with its own timestamp, so the bot's
duplicate drop keys it like any other copy. **Without PremiumVanish there is no wait and a join
posts in the same call, exactly as before.** The metadata convention never defers, so for
metadata-only plugins suppression is **best-effort**: EssentialsX, for one, applies a silent-join
vanish in a join task that runs after the join event, so a join it hides can be checked before the
flag is set.

Ordering stays sane: a quit or a death inside the wait decides the join first, so both go out
together and in order (a join and a leave for a visible player, who players in game saw come and go;
nothing for a vanished one). Never a leave without its join, nor a join after its leave. The
re-checks run on `heimdall-sched` directly, not through `ModuleContext.scheduleOnce`, which tracks
every handle until the module is disabled and would grow with every join.

Both proxies' session listeners now run last (`PostOrder.LAST` on Velocity, `EventPriority.HIGHEST`
on BungeeCord), so a vanish plugin listening to the same events has had its turn. Bukkit's were
already at `MONITOR`.

#### `announceVanishToggles`

A new flat per-server boolean, read live from `ctx.settings()` like `relayEvents`, **default off**.

- **Off:** vanishing or reappearing mid-session posts nothing.
- **On:** a backend mirrors what players in game see. PremiumVanish broadcasts a fake leave when
  somebody vanishes and a fake join when they reappear, so the bridge posts a `leave` and a `join`
  with the same kinds a real session uses. The bot needs no change. A toggle PremiumVanish was told
  to keep silent (`-s`) is not announced, because players saw nothing.
- **Never from a proxy.** A proxy cannot tell an announced toggle from a silent one, and it hears a
  backend's toggle a moment after the backend does, so its copy carries a different timestamp and
  can slip past the bot's duplicate drop and post twice. Both proxy platforms deliver every toggle
  as silent: it still updates the session (a hide still keeps the leave quiet) but never posts.
- **Either way** a toggle posts only when `relayEvents` is on for that instance: it goes through the
  same `relayEvent` choke point. And the session remembers: after a mirrored reappearance the real
  leave posts; after a mirrored vanish it does not; a quiet session hiding again posts nothing;
  turning the setting on after a silent vanish does not repeat a join Discord already has.

Players already online when the module enables (a hot swap, or the module switched on
mid-session) have no join to come, so they are seeded at enable, a hidden one as quiet.

#### Two kinds of failure, answered differently

- **The API moved** (a `LinkageError`, or a reflective lookup failing): the integration logs one
  error naming the consequence and behaves as if PremiumVanish were absent. Fail-open, deliberately
  and unlike ChatControl's fail-closed (D85): failing closed here would silence every player's join
  for good, to protect a staff feature.
- **One call threw** (PremiumVanish's own code, such as a database timeout, or a third party's
  metadata value): that check answers **vanished**, warned at most once a minute. One missing join
  message beats publishing a hidden staff member, and the next call asks again.

#### BungeeCord listeners were never dispatched, and now are

Found while testing this change against BungeeCord's real `EventBus`: BungeeCord's
`EventHandlerMethod` calls `Method.invoke` without `setAccessible`, so a handler declared on a
package-private class is refused, and `EventBus.post` rethrows that as `Error: Method became
inaccessible`. `BungeeSessionListener`, `BungeeChatListener` and the shell's `BungeeLoginGate` were
all package-private. **So on a real BungeeCord, session events, proxy chat relay and the shell's
login gate never ran before this change**, and every unit test agreed with itself by calling the
handler directly. (The Bukkit rule, D87's package-private listeners, is the opposite and is about
Paper's executor cache, which BungeeCord does not have.)

Every BungeeCord listener class, in the core and in the shell, is now public with public handlers.
`BungeeListenerShapeTest` (`:platform-bungee`) and `BungeeShellListenerShapeTest` (`:shell-bungee`)
fail the build on a non-public one, and the session, chat, vanish, backend and login-gate handlers
are all exercised by posting through the real `EventBus`. **The login gate fix is in the shell, so
it takes effect only after a restart**: a live core swap does not replace the shell. The core-side
listeners take effect with the swap.

#### How it is tested

`HeimdallBridgeVanishTest` drives the bridge through the real `ModuleManager` and
`PlayerSessionEvents` with a fake `Vanish` and a controlled clock: suppression of all three kinds,
with and without a session, the quiet-leave rule (and that it skips the lookup), the early
auto-vanish toggle, the deferred join (posted after the window with its own timestamp, a late mark
caught by a re-check, a hide inside the window, quick join and leave both ways, a death inside the
window, a disable inside the window), the proxy anchor (posted 1.5 s after the backend connection, a
mark after the connection, a limbo past 10 s then vanished or visible, a disconnect before any
backend posting nothing, the 1 s re-check, the cap only without the hook, a hide before the
decision, no proxy announcements, a stale quit after a quiet rejoin),
`announceVanishToggles` off and on, silent toggles, the `relayEvents` gate, live flips in both
directions, seeding, teardown on disable and re-enable, and a throwing integration failing closed.
`Vanish.NONE` and a zero wait are pinned as the old behaviour with no timer. `VanishSupportTest`
covers resolution, retry, reload, a moved API, a transient throw answering vanished, the backend
wait (anchor, no cap while watching, the cap without the hook or after a failed one, a login
forgetting the last session, a connection outliving the disconnect, the memory bound), and the hook
coming off through both `close()` and the generation teardown, which also ends the uncapped wait. `BukkitVanishTest`, `VelocityVanishTest` and `BungeeVanishTest` run the real
reflective code against stand-ins for PremiumVanish's classes in the test source sets (the metadata
source, the offline lookups, the event hooks, the pre-change fallback, every event class missing, a
reload, the backend anchor and the login hook on an injected clock, teardown).

#### Limits

- **Not verified on a real server.** No test here has run PremiumVanish itself, and the smoke matrix
  boots servers without joining them. The Velocity plugin id is taken to be `premiumvanish`, with a
  case-insensitive id-or-name match as the fallback, because PremiumVanish does not document it.
- **Mid-session toggles need PremiumVanish (or SuperVanish).** The metadata convention has no
  events, so with only EssentialsX a vanish is seen at the next join, leave or death check and
  `announceVanishToggles` has nothing to announce.
- **A proxy join is posted 1.5 s after the player reaches a backend** when PremiumVanish is
  installed there, however long that takes. A player who spends a minute in an auth limbo has their
  join posted a minute late. That is the price of asking a proxy that cannot know sooner, and it is
  the price the operator chose by running PremiumVanish on the proxy.
- **A swap inside a backend-anchored window (the 1.5 s after a backend connection) drops that
  join.** The new core seeds the player as connected and visible, so their leave still posts later.
  A swap during a limbo does not: that join is held and posted by the new core.
- **Chat is not touched.** A vanished player who talks in public chat is visible to everyone in game
  anyway, and the chat half has its own settings.

### D89 - other plugins can ask whether a player is muted, banned or frozen

**New in 3.1.**

**Before:** the public SPI was the tunnel and nothing else. A plugin with its own way for a player
to talk (Third Place's `/speak` bubbles) could not ask whether that player was muted, so a muted
player could talk through it. The only route in was reflection on
`HeimdallPunishmentsModule.INSTANCE`, which since D87 lives in a per-generation child classloader:
reachable, but a reference into a core that a hot swap retires.
**Now:** `com.heimdall.api.HeimdallPunishments`, found through `HeimdallPunishmentsProvider.get()`
on every platform and also through the Bukkit `ServicesManager`.

#### The surface

- `isAvailable()`, `isMuted(UUID)`, `isMuteHidden(UUID)`, `isBanned(UUID)`, `isFrozen(UUID)`.
- `activePunishment(UUID, String type)` for `ban`, `mute` or `freeze`, returning a
  `HeimdallPunishment` snapshot: id, type, player, name, reason, issued and expiry times in epoch
  milliseconds (`0` for unknown and permanent), issuer, hidden, silent.

Every answer is a read of the in-memory mirror the login, chat and command gates already use, so
each call is safe and cheap from a chat thread. None reaches the bot or the disk.

#### Shaped like the tunnel, for the same reason

The object other plugins hold is the shell's (`ShellPunishments`), published once at shell enable
and never replaced, and it forwards to whichever `PunishmentBackend` the running core bound through
`ShellContext.bindPunishments`. The core's backend (`PunishmentSpiService` in `:platform-common`)
wraps the punishments module and is bound from `HeimdallModules.registerAll`, the one place that
holds the module and sees the contract. Between cores, with no core, with the module switched off,
or when a backend throws, every query answers "not punished" and nothing throws. A plugin that has
to fail closed checks `isAvailable()` itself.

#### Contract 2

`ShellContext` gained a method, so `ShellContract.VERSION` is 2. A contract-1 shell (3.0.0-rc.16)
cannot serve a contract-2 core, so the first release with this API is staged for the next restart
rather than swapped in live, which is the shell's existing behaviour for a contract change.

#### Not added

- **Punishment events** (issued, revoked). A mirror row reaches a server by five routes (bot push,
  full sync, local issue, LiteBans hook, import), so an event that fires once per real punishment
  needs its own design. Polling the boolean is cheap enough for now.
- **Link and whitelist state.** The whitelist mirror is a cache with sliding windows: a miss
  means "ask the bot", not "not whitelisted", so a memory-only answer would be wrong for anyone it
  has not seen lately. Link state lives with the bot. Either would need a call that can block on the
  network, which a chat-thread API must not do.
- **IP, subnet and country bans.** They match a connection, not a UUID.

### D90 - a pending link code is shown in game, as a dialog where the client can draw one

**New in 3.1.**

**Before:** a player who started linking in Discord had to know to type `/linkdiscord` (or, on a
whitelisted server, rejoin and read the code off the kick screen). On a link-only server, which
kicks nobody, they joined and saw nothing.
**Now:** core shows the code by two routes, both ending in `LinkPrompter`:

- **On join.** Two seconds after the join (on a proxy, five seconds after the first backend
  connection; see below), off the join path, core asks `POST .../minecraft/pending-link-code` with
  the same body as `request-link-code`. The route reports and never mints, so asking on every join
  creates nothing. It is one attempt with a 2 s connect and read timeout, not the login path's
  retries: it holds a `heimdall-io` thread while it waits, beside connection attempts and
  `show_link_code`, and is worth less than either. A 404 (an older bot, or `NOT_CONFIGURED`) and
  every other failure mean "nothing pending" and end in a debug line. A server whose API is not
  usable yet does not ask.
- **On push.** The bot sends `show_link_code` `{uuid, username, code, expiresAt, requestedBy?}` to a server
  that declared `linkprompt@1`. It runs on `heimdall-io` and always answers
  `show_link_code_result`: `{shown: true}`, or `{shown: false, reason}` with `not_online`,
  `invalid_uuid`, `missing_player`, `missing_code`, `expired` or `error`. The player is found by
  `uuid`; with no uuid (a link started for somebody who has never joined), by `username`, exact
  and case-insensitive, a Floodgate name verbatim.

`linkprompt@1` is declared by core itself, not by a module (`Capabilities.CORE`, which
`HeimdallRuntime`'s capability source adds to the modules' set). An older bot that does not accept
it gets a debug line, not the "those modules will run" warning, since no module is left
unconfigured. Both routes are installed beside `/linkdiscord` and the
tunnel-level requests of D71: the server that needs this most is the one with the whitelist
module off. `/linkdiscord` is unchanged.

#### Once, not twice

The join check and a push for the same code race by design. The last code shown is remembered
per player, in memory and bounded (1024 players), and the same code is not shown again inside 15
seconds; a different code always shows at once. A push that loses the race answers
`{shown: true, alreadyShown: true}`, since the player does have the code in front of them.

That memory is per process, so it cannot stop a proxy and a backend that both run Heimdall from
each showing the code: both join checks fire. The bot reports a given code to only the first
caller in a short window, so the backend has to ask first. That is the one to win, because it can
open a dialog and the proxy can only send plain text.

So a proxy does not time its check from the login. `PostLoginEvent` fires before the player is on
any server, and a backend join slowed by a resource pack, a limbo or a queue would lose the race.
The proxies report each backend connection to core (`PlayerSessionEvents.backendConnected`, from
Velocity's `ServerPostConnectEvent`, or `ServerConnectedEvent` on a Velocity too old to have it,
and BungeeCord's `ServerConnectedEvent`), and a proxy starts its `PROXY_JOIN_DELAY_MS` (5 s) at
the first backend connection of each proxy session. A server switch is not a join; the login and
the disconnect both start a new session. Every other server asks 2 s after its own join. The proxy
is chosen by role, since `gatekeeper` is what Velocity and BungeeCord resolve `auto` to and what
core already means by "the proxy"; an operator who configures a proxy with another role gets the
server timing.

#### Dialog or chat

`PlatformFacade.linkDialogs()` is the seam, `LinkDialogs.NONE` (chat) by default. Chat is the code
bold and click-to-copy with a hover hint; then "Enter this code in Discord: open the linking panel
and press Confirm Code." and the expiry, relative and rounded; then "Requested by <requestedBy> in
Discord." when the bot names who started the link; then, always, "Only enter this code yourself,
in Discord. Never give it to anyone. If you didn't ask for it, ignore it." On Bukkit those
keep click and hover; on Velocity and BungeeCord they arrive as plain text, because both send
legacy text (D44, D76). Bedrock players, by Floodgate or by a synthetic Floodgate UUID, always get
chat.

On Paper 1.21.7 and later (Paper's dialog API does not exist in 1.21.6) a client on 1.21.6 or
later (protocol 771) gets a notice dialog instead: the code in bold green, the instruction, the
expiry, the requester, the warning, and a "Copy code" button, or "Close" where the server cannot
copy. The client's version
comes from ViaVersion when it is installed, because behind ViaBackwards Paper reports its own
protocol rather than the client's, and from Paper's `getProtocolVersion()` otherwise. A client that
cannot be placed gets chat. The decision is made on the player's own thread; anything other than a
sent dialog runs the chat version instead, so the code arrives once by one route or the other.

That is also why a push answers `shown: true` as soon as the dialog is handed to the player's
thread, before it is built: whichever way that goes, the player is shown the code. The one case
where nothing is shown is a player who quits within that tick, and making the reply wait for the
hop would hold a `heimdall-io` thread on the main thread for every push.

#### Who asked, and the warning

The attack: somebody starts a link in Discord naming a player who is online, then asks that player
to "read me the code", which links the victim's Minecraft account to the attacker's Discord. Both
`pending-link-code`'s `pending: true` answer and `show_link_code` may carry `requestedBy`, the
Discord display name and username of whoever started the link (`"@lerndmina (Wild)"`), and the
warning line is always shown. A display name is anybody's to choose, so it is cleaned first:
section signs, control characters and format characters (bidi overrides, zero-width, the tag
characters outside the BMP) are removed, whitespace collapses, and it is cut to 100 code points.
The handle leads because it is the part nobody can fake. In chat every `.` in the name becomes a
one-dot leader (U+2024): BungeeCord's `fromLegacyText` and Bukkit's fallback turn a word shaped
like a domain into a clickable link (Velocity's serializer does not, so there it is only
harmless). The dialog keeps the name as it is.

`/linkdiscord` is the same route in. The bot answers `request-link-code` for a player with an
unexpired Discord request by handing back that request's own code, so `request-link-code` carries
`requestedBy` (and `expiresAt`) too when it does. The command then shows the prompt's chat lines,
requester and warning included, not "Your Discord Link Code"; a code minted for the player's own
request keeps its old lines and gains the warning.

#### The dialog is reflective, not a Java 21 module

The obvious build, a module compiled against paper-api 1.21.7 at Java 21, cannot work: the core
jar relocates `net.kyori`, and Shadow rewrites every `net.kyori` descriptor in the classes it
merges, so `player.showDialog(dialog)` would ask the server for a relocated `DialogLike` it does
not have. `PaperLinkDialogs` (in `:platform-bukkit-paper`, loaded by name like the Paper tick
source) therefore reaches the whole API through `Method`s resolved once at enable, with Adventure
names joined from fragments as `VelocityText` does. It stays Java 8 bytecode and declines cleanly
on every older server. Classes are loaded without being initialised, because `Dialog`'s static
initialiser reads the server's registries.

Its tests resolve every lookup against `io.papermc.paper:paper-api:1.21.7-R0.1-SNAPSHOT` on the
test classpath only, and drive the full build through the API's own static methods with a
stand-in for the service-loaded server half. Those tests run unshaded, where a literal
`"net.kyori..."` would resolve and pass, so `:app:verifyCoreJar` reads the string constants of
`PaperLinkDialogs`, `VelocityText` and `VelocityHealthSource` in the shaded core jar and fails on
one under `com.heimdall.libs.kyori`. What no test here shows is a real server sending the
dialog or a real client drawing it.

### D91 - `/hd update` checks for itself instead of needing `/hd version` first

**v2:** `/hwl update` refused unless an earlier check had already found something newer, and told
the operator to run `/hwl version` first.
**v3 before this change:** the same gate on `/hd update`, even though the service behind it already
re-checked the bot before installing.
**v3:** `/hd update` (`/hdp update`) always checks the bot first, past its release cache, and then
either installs what it found or says the server is already on the latest version. No earlier
check is needed or consulted.

The gate made the operator do the check by hand whenever the in-memory answer was missing or stale:
with `updatesCheckEnabled` off, or when a release was published after the last periodic check
(twelve hours apart by default). The command then refused to install a release that existed.

**A failed check installs nothing.** If the bot cannot be asked, or answers with no release,
`/hd update` and the dashboard's update button say so and install nothing. Before this, a failed
check fell back to whatever an older check had found, and with no older answer it reported
*"already the latest version"*, which was not known. `checkNow()`, the periodic tick and the join
notice still keep the previous answer through a failed check, because there a stale answer
only informs; here it would decide what gets installed.

### D92 - the roster and the player count say who is vanished

**New in 3.0.2.**

**Before:** `player_list` rows and the health snapshot said nothing about vanish, so the bot's
`/playerlist`, the dashboard's Online Players panel and every player count showed vanished staff to
everybody. The bot side (the `minecraft.server.view_vanished` key, `vanish@1` accepted) had shipped
already and was waiting for a plugin that reported it.
**Now:** a hidden player's row carries `vanished: true` (other rows have no such key), every health
snapshot carries `vanishedPlayers` beside `onlinePlayers`, and `HealthModule` declares `vanish@1`
beside `status@1`.

The plugin reports and never filters. Who may see a hidden player is the bot's permission, and the
roster has no idea who is about to read it.

#### One source of truth

Every answer comes from `Integrations.vanish()`, the integration the chat bridge already asks
before it relays a join (D88). So the roster, the count and the bridge cannot disagree, and the
reach is the same: PremiumVanish or SuperVanish on all three platforms, plus the `vanished` metadata
convention (EssentialsX, CMI, VanishNoPacket) on the Bukkit family. A proxy without PremiumVanish's
proxy half sees nobody as hidden and reports so, the same limit D88 documents for relaying. For a
network, the bot copies the backends' marks onto the proxy's rows, so this matters when a proxy is
looked at on its own, and for the proxy's count.

A join the integration has not decided yet counts as hidden: on a proxy, PremiumVanish learns a
player's state only once they reach a backend, and the bridge waits that out (D88). The roster asks
`joinWaitMillis(player, Long.MAX_VALUE)`, which is positive while a proxy is still waiting and zero on
a backend. The one gap: a proxy whose backend hook could not be registered falls back to a cap
counted from the join, which the roster cannot know, so there it answers at once.

An earlier draft of this (PR #9, September) carried its own Bukkit-only metadata reader and had the
proxies declare nothing. It predated D88 and was rebuilt on it rather than merged beside it.

#### The two counts travel together

The bot shows `onlinePlayers - vanishedPlayers` to anyone without the key, so both come from one read
of the roster: core overwrites the platform's `onlinePlayers` with the size of the same list it
counted. If that read fails, both keys are dropped for the tick rather than sending the total alone,
which the bot would publish with hidden staff still in it. A snapshot with no `onlinePlayers` (asked
while the server starts or stops) is left as it is.

#### Unreadable is hidden, with two exceptions inherited from D88

`Vanish.isVanished` already answers `true` when the vanish plugin throws. Core adds the same answer
if the integration lookup itself throws, Errors included. A wrong "hidden" costs one name missing
from one refresh; a wrong "visible" publishes a hidden staff member.

D88 deliberately fails open in two cases, and they carry over: a PremiumVanish whose API moved in an
update is treated as absent for that core (logged once as an error), and a lookup that cannot take
the resolve lock within two seconds answers "absent" for that call. In both, a vanished player is
reported visible while `vanish@1` is still declared.

#### Threads and cost

Both callers run off the main thread, as `Vanish` requires: the roster handler on `heimdall-io`, the
snapshot on the heartbeat (`heimdall-ws`). They ask once per online player, which D88's callers never
did, so `VanishSupport` now looks for a missing PremiumVanish at most every five seconds instead of
on every call. Looking goes through the plugin manager, and on Spigot that lock is also held for every
synchronous event, so an unthrottled per-player lookup would tie the heartbeat to the main thread.

### D93 - a 304 renews the mirror, and the ban mirror has no timer

**New in 3.0.3.**

**Before:** a `304` to the stored ETag stamped the sync time (whitelist) or did nothing at all
(punishments), and renewed no entry. Every entry ran out at its 24 hour ceiling a day after the
last change to the set, while each poll went on answering `304`, so nothing put them back until
some unrelated change moved the tag. On a proxy that never restarts, IP-banned players got through
from the second day; only a backend that restarted twice a day still refused them.
**Now:** `MirrorStore.confirmUnchanged()` applies a `304` as what it is, a verification of the
whole set: every held entry gets `lastVerified = now` and a renewed expiry, exactly as a reconcile
of the same set would. Both the whitelist and the punishments sync call it. An entry that runs out
on its timer (a read or the sweep) also drops the ETag, the same rule as D12, so the next poll is a
full one. A revoke's `evict` keeps the ETag, because the bot's tag moves once it applies the revoke. A 304 renews only entries the last full sync carried (`MirrorEntry.synced`), so a login confirmation for a player the sync set does not include keeps its #771 ceiling. A file written before that mark existed drops its ETag once on load.

The punishment mirror also stopped expiring on a timer (`MirrorPolicy.noTimedExpiry()`). A stale
ban list fails closed: at worst a lifted ban stays in force until the next full sync or revoke frame. The window is still written as 24 hours so a downgrade reads sane expiries. A
timer fails open, so a bot outage meant nobody was banned. The whitelist keeps its ceiling, because
a stale whitelist entry is the one that lets somebody in. A file written under the old 24 hour
window is read under the new rule, so an upgrade cannot expire it either.

`/unban` and the other revoke verbs ask the bot (`GET punishments/player/<uuid>`) when the mirror
has nothing for the player, and lift what it names by id. With no bot to ask, the reply says so and
that nothing was revoked, rather than "no active ban". `/unbanip <player|address>` (node
`heimdall.punishments.unbanip`) lifts the IP ban on a player's last address, whichever account it
was issued on, so an alt caught by a ban can be let in by its own name.

### D94 - opt-in automatic updates, and a signed feed that can hold them back

**New in 3.1.0.**

**Before:** the plugin only ever told admins a release existed; installing it was `/hd update` by
hand on every server. Bifrost had no way to reach admins in game, or to stop a bad release
spreading, short of shipping another release.
**Now:** `/hd autoupdate off|restart|empty|live` (saved as `updatesAuto` in `bootstrap.yml`).
`restart` installs for the next restart; `empty` also swaps live once nobody is online; `live`
swaps at once, for proxies. `AutoUpdater` runs after each periodic check and refuses a
pre-release (decided from the version string, so it holds while the bot serves release
candidates), a release without a checksum, one that already failed here, and anything younger than
24 hours. Before a live swap it writes `auto-update.properties`; the next core reconciles that
record at start, because the core that asked for the swap is the one replaced. The new core counts
it a success only once its enable has finished (`confirmStarted()`, the last step of each platform
bootstrap), so a core that throws late in its start is rolled back by the shell and the old core
finds the record. A swap the shell accepted but that has not replaced the core after three minutes
(the shell refused the new core at load) counts as failed too. A failed swap is
recorded, the restart install is undone (`UpdateInstaller.revert`; the proxies back the running jar
up as `backup/previous.jar` before overwriting it) and admins are told. Unset, `/hd version`, `/hd update`
and a weekly join reminder mention the command. A Windows proxy whose running jar cannot be
replaced gets the data-folder download reported as needing a manual move, never as installed, and
it is not swapped live. A version blocked after the updater installed it for the restart has that
install undone, unless an admin has run `/hd update` since. Each install carries a stamp from
`UpdateService.installCount()`, and the updater only undoes or swaps in an install whose stamp is
still current, so a manual install also drops a held automatic swap. One install runs at a time.
A mode change away from live swapping, while the swap is held or during its download, sets it
aside for the restart; it is offered again if the mode goes back while its install is still
current. A plain restart-mode install is never swapped in later. The proxy installers back up the
jar in `plugins/` only until they first replace it, and only when its plugin.yml names the running
version, so a backup is never of another version; with none, an undo says so.

The feed (`com.heimdall.core.feed`) is fetched unauthenticated from
`https://api.bifrost.gg/plugin/feed` at start and every six hours with jitter, with
`If-None-Match`, 10 s connect and read timeouts, 30 s for the whole body, and a 64 KiB cap. It is an envelope around a payload signed with
ECDSA P-256 / SHA-256 (Java 8 has no Ed25519), verified against `FeedKeys`, compiled in: control of
the hosting or the DNS is not enough to message the fleet. `FeedKeysReleaseTest` fails a
non-SNAPSHOT build with no key, so no release ships without the brake. A serial that only goes up stops a
replay of an older signed feed. It carries only announcements (plain text, rendered with
`Component.text`, links shown as text and only for heimdall.gg, bifrost.gg and
github.com/Bifrostdotgg) and four switches the updater reads as `FleetControls`: `paused`,
`blockedVersions`, `urgentVersions` (skip the soak) and `minimumVersion` (a stronger notice). None
of them can make a server install anything it would not have installed by hand, and none applies
to `/hd update`. No feed, or an unreachable one, is "no controls": an outage alone never stops an
update. `announcementsEnabled: false` turns all of it off. The feed is written on the license
system's `/admin/plugin-feed` page (Heimdall repo) and cached by the gateway.

---

### D95 - the whitelist mirror outlasts its window while the bot cannot be asked

**Before:** a whitelist entry stopped being served 60 minutes after its last confirmation, or at
most 24 hours after it with recent activity. An outage longer than that refused whitelisted players,
because no poll was succeeding to renew them.
**Now:** the entries the last full sync carried are kept for `outageHoldHours` after their last
confirmation, 168 by default. They are still not served by an ordinary read. A login past the window
asks the bot, and only when that fails does the `whitelist-only` fallback use the held entry
(`MirrorStore.getHeld`). So the hold needs no judgement about whether the bot is down: the login that
relies on it has just found out.

The #771 ceiling is unchanged and still limits what a player's own activity can do. The hold is
separate from it and longer. What it costs is that a removal made during an outage is not enforced
until the plugin reaches the bot. The bot saying a player is not whitelisted drops their entry at
once, so a later failure cannot admit them. Nothing is held for a player only a login confirmed, or
with the pre-warm poll switched off, because no sync would ever prune those.

A link code drops the entry too, since the bot is refusing that login. A 401 or 403 from the bot
itself, and a server with no guild, do not use the hold: the bot is there, and the refusal is about
this server. A 403 page from a proxy in front of the bot still counts as an outage. The bot's
`outageHoldHours` is clamped to 0 to 720.

## Structure

These change no behaviour, but they are the reason the v3 code does not look like v2's.

### D20 — one request path instead of four

v2 had four copy-pasted ~90-line request methods that had drifted: three carried their own retry
loop, only two logged the attempt number, one accepted any 2xx while the others insisted on exactly
200, and one silently swallowed a failure to read the error body. v3 has one `RequestExecutor`.

### D21 — no telescoping constructors, and no positional value types

v2's `WhitelistResponse` had five telescoping constructors, four of which existed only to pass
defaults. v3 models use builders or named factories throughout. The sharper failure is the one that
still compiles: four nullable Strings in a row, with nothing to say which is the ETag and which is
the hash.

### D22 — response models carry `equals`/`hashCode`

Change detection is value comparison. Identity comparison answers "it changed" every time, which
turns a cheap poll into a permanent rewrite of whatever it feeds.

### D23 — `http` does not depend on `config`

The `BootstrapConfig` → `ApiSettings` adapter lives in `com.heimdall.core.wiring`. Phase 1b adds a
second source for the same settings (remote config over the tunnel), which an adapter bolted onto
`ApiSettings` would have had no room for.

### D34 — core owns a JSON value type, so Gson stays private

**New in v3.**

Gson is `implementation` in core, so it is not on a feature module's compile classpath. Phase 1b is
the first time core has to hand a module something JSON-shaped — tunnel payloads, and a module's own
remote-config settings — so `com.heimdall.core.json.Payload` is the one type both speak, and
`Envelope` lives beside it purely so it can reach `Payload`'s package-private Gson bridge and build
a frame without serialising and re-parsing a payload that was just constructed.

`Payload.hashCode` is computed rather than delegated: Gson's `JsonPrimitive.equals` compares numbers
by value while its `hashCode` branches on the concrete `Number` subclass, so a parsed `1` and a built
`1` are equal and hash differently. Payloads are compared for change detection (D22) and could end
up as map keys, which is exactly where that inconsistency loses entries.

### D35 — Adventure is core's one `api` dependency

**v2:** section-coded `String`s passed all the way down, re-interpreted per platform at each call
site.
**v3:** everything user-visible is a `Component`, rendered once at the edge by
`com.heimdall.core.text.Msg`.

`Component` is genuinely in core's public signatures — `Msg` returns one, a pipeline `Verdict.deny`
carries one — so `adventure-api` is declared `api` and core applies `java-library` for it. The legacy
serializer stays `implementation`: it is how `Msg.legacy` is built, not part of what it promises.
Every other module keeps a build file where `implementation` is the only option, which is the right
default. MiniMessage is deliberately absent until the dashboard templates that would produce it
exist.

### D36 — one `Registration` handle instead of paired add/remove methods

**New in v3.**

Every registry returns an idempotent `AutoCloseable` rather than exposing `removeX(handler)`.
Unregistering by identity does not work for lambdas — v2's answer was to keep handlers in fields
purely so they could be removed, or more often to never remove them — and a handle is what makes
ownership trackable, which is what D30 is built on.

### D37 — the WebSocket library sits behind a core-owned seam

**v2:** `WebSocketClient` was written directly against `java.net.http.WebSocket`.
**v3:** `TunnelSocket` / `TunnelSocketFactory` / `TunnelSocketListener`, with one small adapter class
naming nv-websocket-client.

The library was chosen for a constraint that has nothing to do with its API — it is the only mature
client with no logging facade, and legacy Spigot ships no slf4j — and that constraint could change.
The seam is also what makes the invariants testable: a real server cannot be made to black-hole a
connection, error and close simultaneously, or refuse the next four attempts and then accept.


### D48 — the entry points do not contain the wiring

**v2:** `HeimdallPaperPlugin` was 1,086 lines and `HeimdallVelocityPlugin` was 1,311, both of them
`JavaPlugin`/`@Plugin` subclasses doing the same assembly differently.
**v3:** each entry point is a ~40-line shell; a `BukkitBootstrap`/`VelocityBootstrap` owns the order
things are built in; and everything that is not platform-specific lives once in
`com.heimdall.core.wiring.HeimdallRuntime`.

Wiring is exactly the kind of work where duplication is invisible — both files compile, both boot,
and the divergence surfaces as a bug that reproduces on one platform. It also could not be looked at
without starting Minecraft, so it never was. None of the assembly needs a server: it needs a
`PlatformFacade`, which exists precisely so it does not.

The remaining per-platform bootstrap is short enough to compare side by side, which is the point.

### D49 — the platform seam is four small interfaces, not one wide one

**v2:** no seam at all; core and platform were the same classes.
**v3:** `PlatformFacade` answers seven questions, and four of the answers are focused interfaces —
`PlayerDirectory`, `SchedulerBridge`, `ConsoleBridge`, `Integrations`.

A module that only looks players up takes a `PlayerDirectory` and is testable with four lines of
fake. One that took a whole `PlatformFacade` would need a fake for the console, the scheduler and
three optional plugin integrations it never calls — which is how a test suite ends up asserting
against mocks instead of behaviour.

`InstanceRoleDetector` is the same idea inverted: the platform supplies two booleans and the
*policy* that turns them into a `ServerRole` lives in core, so it is identical everywhere and the
whole matrix is testable without a server.

### D50 — proxy detection reads the server's config files, not its API

**v2:** did not detect anything; role was not a concept.
**v3:** reads `settings.bungeecord` from `spigot.yml`, and Paper's velocity switch from `paper.yml`
or `config/paper-global.yml`, through core's own relocated SnakeYAML (`YamlProbe`).

Paper's switch has moved class three times since 1.16 — `PaperConfig.velocitySupport`, gone in 1.19,
`GlobalConfiguration` after that — while the YAML key it is loaded from has changed once, when the
file was renamed. An API-based check would need a reflective probe per Paper generation, each of
which is a place to be silently wrong.

Bukkit's own `YamlConfiguration` would have done the parsing, and is not used: it binds to the
server's bundled SnakeYAML, whose API changed incompatibly at 2.0, so the answer would depend on
which version the server happens to carry. Reading it ourselves also makes the whole thing testable
against a fixture directory — which is how the role matrix is tested at all.

---

## Deliberate non-departures

Places where v3 keeps behaviour that looks wrong, so nobody "fixes" it by accident.

### N1 — `extendOnEvent` sets rather than extends

It assigns `now + windowMs` (capped), so a **shorter** window shortens an entry's expiry — a
120-minute join extension landing after a 180-minute leave extension pulls the expiry back in. That
is v2 verbatim. The plausible improvement is `max(current, capped)`, deferred to 1d so that a
behaviour change and the first real caller do not land in the same commit.

**1d has the first real caller now — the whitelist module's join and quit windows — and the decision
is to leave it alone.** Two reasons, and the second is the one that settles it:

- the reachable case is narrow. It needs a quit to land before the join that preceded it, which the
  asynchronous dispatch (D52) makes possible but rare, and the cost when it happens is an entry that
  expires an hour early and is then re-verified against the bot on the next login. That is the system
  working, just with one extra request;
- `max(current, capped)` is not obviously the safer rule. It makes every window a floor, so a leave
  extension can only ever push an entry further out, and the thing standing between that and
  indefinite access is the #771 ceiling alone. Weakening one bound and leaning harder on the other is
  a change that wants its own reasoning and its own tests, not a line changed in passing while
  shipping the first consumer.

Left as a real option rather than closed: if a server is ever seen re-verifying far more often than
its windows suggest it should, this is the first thing to look at.

### N2 — the whitelist-sync ETag asymmetry between HTTP and WebSocket signing

HTTP signs the path **including** the query string (`req.originalUrl`); the WebSocket upgrade signs
it **excluding** one (`url.pathname`), even though the signature travels as a query parameter. This
is the bot's real behaviour and is named loudly in `HmacSigner`'s two methods rather than smoothed
over.

### N3 — YAML comments are lost on save

SnakeYAML discards them at parse time.

**The original justification was wrong and is corrected here rather than deleted**, because it is the
reasoning somebody will reach for again. It said saves come from the setup flow, which only ever
rewrites a file it wrote itself. `/hd setup` exists as of 1e and that is still not true: guild
discovery saves over the file unprompted the first time it answers, the v2 migration writes it from
a file somebody else authored, and every install that predates the setup command was hand-written.
Hand-written comments really are being lost, on real installs.

It is still the right trade, for a different reason: the alternative is carrying a
comment-preserving YAML editor to protect four keys and a cache. What the loss is not allowed to be
is *surprising*, which is why the one field the plugin writes on its own initiative is called
`guildIdCache` on disk (D54). The name is the only thing in that file that can explain itself, since
a comment saying so would not survive the next save either. Unknown keys are still preserved (D19);
only the comments around them are not.

### N4 — the client still sends a ping the bot ignores

The bot special-cases exactly `identify`, `pong`, `health` and `console_line`. There is no `ping`
case, so a **client-initiated** ping gets no reply and does not refresh liveness — it lands where
`trace.report` does. Client liveness derives entirely from answering the *bot's* pings, or from
sending `health`, which the sweep does count.

The heartbeat sends one anyway. It is harmless, and it is what the deployed v2 fleet does, so
removing it would be a wire change made in passing rather than a decision anyone took. Making a
client ping meaningful is a bot-side capability decision for a later phase; inventing it here would
produce a plugin that looks healthy in testing and gets reaped in production.

### N5 — a capability id and a module id are not the same string (RESOLVED bot-side)

`Capabilities.WHITELIST` is `whitelist@1`; a config document files that module's settings under the
unversioned id `whitelist`. If the bot compared the two with exact string equality then nothing would
match and the client would receive config for no modules at all — silently, because an empty push is
a perfectly valid push.

**The bot side has since decided, and this is now settled.** It narrows with `capabilityModuleId()`
— the base name — so `whitelist@1` does match the `whitelist` key, and versioned ids work as
designed. `stub-bot` implements the same rule, and `TunnelStubIntegrationTest` asserts the
resolution rather than the hazard.

Left in this file rather than deleted: the entry is why `Capabilities.moduleId()` and
`Capabilities.version()` exist, and the failure it describes is the one somebody will go looking for
the next time a module runs with no configuration.

### N6 — the declared capability set is a snapshot taken when the socket opened (RESOLVED in 1d)

**Superseded by departure D55, and left here because the reasoning below is still how somebody will
arrive at the question.**

The hazard was real and its fix came from the opposite direction to the one this entry expected. The
set is no longer the *enabled* modules but the *registered* ones, and registration happens before
`start()` and never changes — so there is nothing left for a mid-connection toggle to make stale, and
the asymmetry described below no longer exists in either half. What forced the change was not this
entry but a deadlock: an empty set is not a v3 handshake at all, so a fresh install never negotiated
v3 and never received the config that would have enabled anything.

The original entry follows.

`identify` is sent once per connection, so the capability set the bot has been told about is
whatever was enabled at that moment. A module toggled while the tunnel is up is not reflected until
the next reconnect.

The consequence is asymmetric, and both halves are tolerable today. A module switched **off** leaves
the bot pushing config nothing reads — harmless. A module switched **on** may receive no config
until the tunnel next reconnects, and runs on its built-in defaults or its disk cache until then.

Reconnecting to re-advertise would fix it and is deliberately not done: dropping a working tunnel to
update metadata would make every dashboard toggle a brief outage, which is a worse trade than a
delayed config push. Whether the protocol should instead gain a live capability update is a bot-side
decision for phase 1f — not invented here, because a client announcing capabilities in a way the bot
does not understand looks correct in testing and is ignored in production.

### N7 — a role sync diffs against *inherited* groups, and that is v2's behaviour

`GroupDiff` is fed what LuckPerms reports from `user.getInheritedGroups(...)`, which includes groups
held transitively through another group rather than directly. Two consequences follow, and both are
v2's, reproduced deliberately:

- a managed group the player inherits (rather than holds) is already in "current", so it is never
  *added* — correct, since granting it would change nothing;
- the same group, when the dashboard drops it from the target set, **is** listed for removal, and
  removing the direct node does nothing because the player still inherits it. The sync then logs a
  removal that did not take effect.

The alternative — diffing against directly-held nodes only — changes which groups get written on
every sync for every server that uses group inheritance, which is most of them. That is a behaviour
change with a real blast radius and no reported complaint behind it.

**Do not "fix" this in 1d without deciding it explicitly.** The decision needs the bot side in the
room: what the dashboard means by "this player has this group" is the actual question, and the
plugin's diff is downstream of the answer.

**Update (reverse role sync):** join-time `currentGroups`, the `rolesync.groups` frames and the forward diff above all read the non-contextual ownership query (`LuckPermsIntegration.ownedGroupsOf`): a parent held in any server context counts as held. A forward removal clears every node granting the group, in any context or expiry, and a target naming a group held only in another context adds no global node beside it. Inherited groups are still counted, so the two consequences above are unchanged. The forward diff once read contextual groups, which left a `server=lobby` rank in place when a push dropping it was applied on another server, while that server's reverse frames kept reporting it.

### N8 — v2's `cleanupUser` is not ported yet

v2's Velocity LuckPerms manager exposed `cleanupUser(uuid)`, which drops a user from LuckPerms'
in-memory cache so the next read comes from storage. Nothing called it on a schedule; it existed for
callers who needed fresh data.

`LuckPermsBridge` has no equivalent, because in 1c nothing read groups on a cadence — the login path
loads the user itself and the role-sync module did not exist yet.

**Decided in 1d: it is not needed, because there is no loop.** The role-sync module has no polling at
all. It reacts to a pushed snapshot and to a login answer, and in both cases the snapshot is the
*bot's*, carried on the event, rather than something read back out of LuckPerms. The only read of
LuckPerms' own state is the one `setPlayerGroups` does internally to compute the diff, and that loads
the user from storage when it is not cached — which is the behaviour `cleanupUser` exists to force.
Invalidating beforehand would buy nothing and cost a storage round trip on every sync.

The condition that would change the answer is worth writing down, because it is the shape of the
2.4.0 outage (D7) in a different place: **if the role-sync module ever grows a periodic reconcile
that reads current groups and compares them against a snapshot it is holding, it needs an
invalidation step**, and `LuckPermsBridge` needs a method for it. Until then, adding one would be
adding a cache-management API with no cache to manage.

Separately, 1d did close a *different* staleness hole in the same bridge: a resolved `LuckPerms`
handle is now dropped whenever a call using it fails, so a LuckPerms hot-reloaded under a running
server heals on the next call instead of leaving `isAvailable()` answering `true` about a shut-down
instance forever.

---
### D96 - chat is relayed after other plugins have handled it, on every backend

**Before:** without ChatControl (D85) the Bukkit chat listener checked and relayed each line in one
handler at `NORMAL`. A plugin that works later could still cancel, rewrite or redirect the line, and
Discord kept the original.
**Now:** the two halves are always separate. `NORMAL` runs the checks, and the relay waits for `MONITOR` of
the last chat event the server fires: the legacy one on Spigot, Paper's `AsyncChatEvent` where it
exists, through the hand-off D85 describes. A cancelled line is not relayed. Neither is one the
checks blocked or never saw, even if a later plugin un-cancels it.

**A plugin that cancels every line and delivers it itself relays nothing.** From the outside its
public channel and its staff channel look the same, so dropping is the safe answer.
`relayChatEarly` in `bootstrap.yml` (default false) puts the relay back at `NORMAL` for a server where
all chat may be public. It is ignored with ChatControl installed. It is local because it depends on
which plugins one server runs. The bridge logs one line at start that names the setting, since such a
server otherwise goes quiet with nothing to say why. Neither proxy listener changes: both already run
last.

**The shadow-block rule stays ChatControl's.** Dropping a line whose audience is the sender alone is
right for ChatControl, whose behaviour is known. Elsewhere a small audience also means ranged chat, or
a plugin that empties the recipients and sends the line itself, and those lines were always relayed.
Text rewritten in `AsyncChatEvent` is not seen either: its message is an Adventure component (D43).

## Seams named but not built

Shapes that phase 1c decided and phase 1d implements. They are recorded here so 1d builds the agreed
thing rather than improvising one, and so a reviewer can object *now* rather than to the code.

### S1 — join and quit arrive as notifications, not as a third pipeline

**BUILT in 1d**, exactly as specified below. `com.heimdall.core.session.PlayerSessionEvents` is the
dispatcher; `BukkitSessionListener` and `VelocitySessionListener` push into it; `ModuleContext`
exposes `onPlayerJoin` / `onPlayerQuit` with the usual tracked registrations. The two details 1d
settled beyond the shape are in D52.

Platform adapters push join and quit into core through a `PlayerSessionEvents` dispatcher: the
adapter supplies a `PlayerHandle` and a timestamp, modules subscribe through `ModuleContext` with
the usual tracked registrations, and the handle is unwound when the module is disabled like every
other registration.

Two things it is deliberately **not**:

- **Not a third `Pipeline`.** A pipeline exists to arbitrate a decision — allow, deny, abstain,
  ordered by priority, first denial wins. Join and quit have no decision to arbitrate: the player is
  already in or already gone. Modelling them as one would invite an interceptor to "deny" a quit,
  and the pipeline's whole vocabulary would be wrong.
- **Not more `PlatformFacade` methods.** The facade answers questions core asks the platform.
  This is the platform telling core something happened, which is the opposite direction, and
  bolting it on would make every platform implement a listener registry as well as a set of
  accessors.

1c deliberately ships no join/quit listeners at all rather than dead ones: nothing consumes the
events until the whitelist mirror lands in 1d (its `extendOnEvent` window is the first real
consumer), and a listener with no consumer is a listener nobody will notice has stopped working.

### D51 — the identify_ack is read the way the bot actually writes it

**Earlier v3 client:** required the ack to echo the identify's id, and read `accepted` as a boolean.
**Now:** the id is not compared at all, and `accepted` is read as the list of capabilities the bot
will honour.

Both were assumptions about the bot, and both were wrong in the same direction — they would have
made every connection to a real v3 bot fail to negotiate v3, while the bot believed it had:

- the bot sends `id: nanoid()`; it does not correlate the ack with the identify. The echo check
  would have discarded every ack it will ever send, so the client would have timed out into
  v2-compat on every connection. Cross-socket delivery is already impossible without that check —
  `TunnelClient`'s callbacks carry a generation and stale ones are inert (D24) — so it was a second
  layer built on a false premise about the first;
- `accepted` is a `string[]`. `Payload.bool("accepted", false)` over a JSON array returns the
  fallback, so the client would have logged "the bot refused this plugin's protocol version" at
  SEVERE and dropped to v2-compat on every successful handshake.

There is no refusal frame in this protocol at all: a capability the bot does not support is simply
absent from `accepted`, and an empty list is a *successful* handshake with a bot that recognised
none of what this build declared. The boolean is still read, but only to detect an explicit refusal
from a bot answering the older shape.

Caught by transcribing the bot's `feat/minecraft-v3-protocol` branch into `stub-bot` rather than by
testing — which is exactly what a fixture that claims to be executable documentation is for. The
tests that pinned the old behaviour were pinning a client-side belief, not a contract.

