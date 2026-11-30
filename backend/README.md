# Asteroid Breaker backend (Java)

The game server, in Java 21 and Spring Boot 3. It is a port of the Node backend kept on the `node-backend` branch: it
speaks the same HTTP and WebSocket protocol and uses the same Postgres tables, so an existing database works as it is
(the first start upgrades it, see Migrations).

## Run

With Docker (Postgres and the app):

    docker compose up --build

The API and `/ws` are then on `http://localhost:3001`. Compose also publishes Postgres on `127.0.0.1:5432`.

Without Docker, against any Postgres (Java 21 and Maven):

    export DATABASE_URL=postgres://asteroid:asteroid@localhost:5432/asteroid
    mvn spring-boot:run

## Test

    docker compose up -d db
    export DATABASE_URL=postgres://asteroid:asteroid@localhost:5432/asteroid
    mvn test

The tests need no network: the breached-password check is switched off for the server tests (`BREACH_CHECK=off`) and
is tested against a local stand-in for the range API. They use random names in the database they are given, and
`MigrationsTest` works in private schemas it drops again.

| Test class | What it covers |
| --- | --- |
| `ServerTest` | the whole service on a random port: accounts, versioned saves, a ranked match to the end, a disconnect, errors, CORS, `Cache-Control`, sockets closed when their session ends, the session re-checked on `queue`, a server shutdown that must not decide a match |
| `AccountTest` | password rules, Argon2id and the upgrade of old hashes, recovery codes, forced change, account deletion, usernames (control characters, case), WebSocket origins, headers, request log, summary, database outage (503), a slow database wake, sockets while the database is down, query timeout |
| `LimitsTest` | per client and per account rate limits, recovery limits, health, unknown token and save write limits, `Retry-After`, `X-Forwarded-For`, socket caps |
| `MigrationsTest` | upgrading a database made by the first releases without losing data, once-only, concurrent starts, a failing migration |
| `PasswordPolicyTest` | the length, common and context rules and the range-API client (prefix only, one retry, fail open, timeout) |
| `CryptoTest` | scrypt and Argon2id test vectors, hash format, the limit on concurrent hashes, recovery codes |
| `LimitsUnitTest` | the rate limiter, the client address, the logged path |

Without Java installed, run the tests in the Maven image (PowerShell, from this folder, after `docker compose up -d db`):

    docker run --rm -v "${PWD}:/work" -w /work -e DATABASE_URL=postgres://asteroid:asteroid@host.docker.internal:5432/asteroid maven:3.9-eclipse-temurin-21 mvn -B test

## Configuration

| Variable | Default | |
| --- | --- | --- |
| `DATABASE_URL` | none, required | `postgres://user:pass@host:port/db?params`, converted to a JDBC URL with the query kept; a `connectTimeout`, `socketTimeout` or `loginTimeout` in it overrides the defaults below |
| `PORT` | `3001` | |
| `ALLOWED_ORIGINS` | `http://localhost:5173` | comma separated; the origins allowed for CORS **and** for opening `/ws` from a browser. Off Render, pages on `http://localhost:<any port>` and `http://127.0.0.1:<any port>` may open `/ws` too |
| `SESSION_TTL_DAYS` | `30` | clamped to 1 to 90 |
| `RENDER` | unset | marks the Render host: the default of `TRUSTED_PROXIES` becomes 1, and local-development origins are no longer added for `/ws` |
| `RENDER_EXTERNAL_URL` | set by Render | when set, the server requests `<url>/api/live` every 2 minutes so that the free plan does not put it to sleep |
| `KEEP_AWAKE` | `on` | `off` stops those requests |
| `TRUSTED_PROXIES` | `1` when `RENDER` is set, else `0` | how many proxies in front of the app add an entry to `X-Forwarded-For`; see Client address |
| `BREACH_CHECK` | `on` | `off`, `false` or `0` switches the breached-password check off (no outgoing request is made) |
| `BREACH_CHECK_URL` | `https://api.pwnedpasswords.com/range/` | the range API; only for tests or a mirror |
| `AUTH_LIMIT_PER_MINUTE` | `12` | requests per client per minute that check or set a password |
| `HEALTH_LIMIT_PER_MINUTE` | `60` | `GET /api/health` requests per client address per minute (it runs a database query) |
| `BAD_TOKEN_LIMIT_PER_MINUTE` | `120` | requests per client address per minute that carry a bearer token the database does not know |
| `SAVE_LIMIT_PER_MINUTE` | `120` | `PUT /api/save` requests per account per minute |
| `WS_MAX_SOCKETS` | `400` | open WebSockets in total |
| `WS_MAX_SOCKETS_PER_CLIENT` | `20` | open WebSockets per client address |
| `WS_MAX_SOCKETS_PER_ACCOUNT` | `3` | open authenticated WebSockets per account |
| `LOG_SUMMARY_SECONDS` | `60` | the interval of the summary log line |

Fixed in the code or in `application.properties` (change them there):

| Setting | Value |
| --- | --- |
| database pool | 5 connections, 9 s to get one (`Config.POOL_TIMEOUT_MS`) |
| database connect, login and socket timeout | 8 s, 8 s, 10 s |
| database query timeout | 5 s (`spring.jdbc.template.query-timeout`) |
| HTTP connection read timeout, keep-alive | 10 s, 15 s |
| WebSocket | 4096 byte messages, idle timeout 2 minutes (the client pings every 2 s), 5 s to authenticate, send timeout about 20 s |
| breached-password request | 1.5 s per try, one retry |

Credentials are never logged.

## Passwords, sessions and recovery

There is no email. The password reset method is a one-time **recovery code**.

- New passwords are 15 to 128 characters (Unicode characters, not bytes) with no composition rules. They are refused
  with a reason (`400`, code `weak_password`) when they contain the username or the name of the game, are on the small
  built-in list of common passwords (`src/main/resources/common-passwords.txt`, which also catches a common word
  followed only by digits, repeats and keyboard or number runs), or appear in a known breach.
- Breach check: Have I Been Pwned range API. Only the first 5 hex characters of the SHA-1 of the password are sent
  (k-anonymity) with `Add-Padding: true`; the suffix is compared here. 1.5 s timeout, one retry, then the password is
  **allowed** and the failure is logged without any password material (fail open). `BREACH_CHECK=off` removes the call.
- Existing accounts keep logging in with the password they have, whatever its length.
- Hashing: Argon2id (19 MiB, 2 passes, 1 lane, 16 byte random salt per password, 32 byte hash) from the BouncyCastle
  already used, stored as `$argon2id$v=19$m=19456,t=2,p=1$<salt>$<hash>` in `users.password_hash` (the `salt`
  column is empty for these rows). Old scrypt hashes are still verified and are replaced by an Argon2id hash after the
  next successful login (only if the stored hash did not change in the meantime).
- At most 2 hashes run at the same time (about 19 MiB each, the container has 512 MB); a request that cannot get a
  slot within 5 s answers `503` with code `busy`. At most 6 requests wait for a slot; a seventh gets the `503` at
  once. (At 0.1 CPU a hash takes about 0.8 s, so the server does roughly one sign-in a second; see `docs/capacity.md`.)
- A username that does not exist costs the same Argon2id check as a wrong password and gets the same answer, so
  neither the response nor its time tells which usernames exist. (Registration still answers `409` for a taken name.)
- Recovery code: 20 random characters (100 bits) from an alphabet without look-alikes, shown as `XXXXX-XXXXX-XXXXX-XXXXX`,
  returned once by register, recover and `POST /api/auth/recovery-code`. Only its SHA-256 is stored. Case, dashes and
  spaces do not matter when it is typed. It is single use: the code is matched inside the `UPDATE` that sets the new
  password, so two simultaneous requests with the same code cannot both succeed.

Routes (errors are `{"error": "...", "code": "..."}`):

| Route | Notes |
| --- | --- |
| `POST /api/auth/register` `{username, password, accepted: true}` | `accepted` = terms and privacy policy accepted and 13 or older, else `400` code `terms_required`; returns `{token, user, recoveryCode}` |
| `POST /api/auth/login` `{username, password}` | returns `{token, user}` and `mustChangePassword: true` when a change is forced |
| `POST /api/auth/password` `{currentPassword, newPassword}` | returns `{token}`; every older session is revoked; wrong current password is `403` code `wrong_password` |
| `POST /api/auth/recover` `{username, recoveryCode, newPassword}` | returns `{token, user, recoveryCode}` (a new code); revokes all sessions; wrong user or code is `401` code `invalid_recovery` (the same answer for both) |
| `POST /api/auth/recovery-code` `{password}` | returns `{recoveryCode}`, replacing any earlier code |
| `POST /api/auth/logout` | `204`, ends this session |
| `POST /api/auth/logout-all` | `204`, ends every session of the account |
| `DELETE /api/account` `{password}` | `204`, deletes the account (below) |
| `GET /api/live` | `200` without touching the database |
| `GET /api/health` | `200` after a `SELECT 1`; `503` when the database does not answer; `429` past 60 a minute per client address |

A wrong password for a signed-in user (change, new code, delete) is `403`, not `401`, because the session itself is fine.
`429` code `rate_limited` is a rate limit answer; every one carries a `Retry-After` header (seconds, readable from a
browser page through `Access-Control-Expose-Headers`). Every answer carries `Cache-Control: no-store`.

A username that contains a control character (NUL and the rest of U+0000 to U+001F and U+007F to U+009F) cannot exist:
sign in and recovery answer it like any unknown name (`401`), registration with it is `400`. A new username that matches
an existing one ignoring case (`Pilot` and `pilot`) is refused with `409`, also when two such registrations arrive at
once (they wait for each other on an advisory lock). There is no unique index on the lower-case name, so duplicates
made by older releases keep working; sign in still matches the name exactly.

Ending a session closes its WebSockets with 4001 (an unfinished match is forfeited like any disconnect): logout closes
the sockets of that session, logout-all, a password change and a recovery close every socket of the account. A socket
re-checks its session whenever it sends `queue` (one query), because `scripts/force-password-change.sql` runs outside
the server: a session that is gone closes it with 4001, a forced password change with 4003.

### Forced password change after a compromise

The owner sets the flag with `scripts/force-password-change.sql` (psql 12 or newer):

    psql "$DATABASE_URL" -v username=some_player -f scripts/force-password-change.sql   # one account
    psql "$DATABASE_URL" -v username='*'          -f scripts/force-password-change.sql   # every account

In one transaction it sets `users.must_change_password`, deletes the sessions of those accounts and clears their recovery
codes, and prints how many it changed. While the flag is set the account can sign in (`mustChangePassword: true` in
the answer), but every other private route and the WebSocket answer `403` with code `password_change_required` (the
WebSocket sends `{"type":"error","code":"password_change_required"}` and closes with 4003) until
`POST /api/auth/password` succeeds, which clears the flag. Signing out and signing out everywhere are allowed.

### Expired sessions

A session ends `SESSION_TTL_DAYS` (default 30) after it was made; an expired token is refused. The row stays in
`sessions` until `SessionPurge` deletes it: the first run is a minute after start, then every hour, in batches of 5000
rows, logging only the number deleted (`Deleted N expired sessions.`). A failed run is logged without details and
tried again an hour later. Tested in `SessionPurgeTest`. So an expired session row is kept for at most about an hour
after it expires, as long as the server is running; a server that is asleep deletes nothing until it wakes.

### Deleting an account

`DELETE /api/account {password}` removes the user row; sessions, save, stats and rating go with it (`ON DELETE CASCADE`).
`matches` has no cascade, so the rows in which the user played, as winner or loser, are deleted first, in the same
transaction. **Decision for the opponent:** their match history entry for a game against the deleted user is deleted
with it, so no row that names the deleted user remains. The opponent's own win and loss counters (`player_stats`) and
rating are not recalculated: they are aggregates that do not identify the deleted user. No endpoint reads the `matches`
table today, so nothing visible changes for the opponent. The user's open WebSockets are closed (4004) first; a match in
progress counts as a forfeit for the deleted user and the opponent is told as usual. Hosting providers' own request
logs and backups are outside the app's reach.

## Limits

- Per client address (see below): 12 requests a minute that check or set a password (register, login, recover,
  change password, new recovery code, delete). Recover also has 10 requests an hour per client.
- Per account, failures only (a success starts over, and an unknown username is counted like a known one): 10 failed
  password checks in 15 minutes locks sign in, change, new code and delete for that account; 5 failed recoveries in an
  hour lock recovery for it. This also means someone who knows a username can lock that account out for up to 15
  minutes; that is the usual price of an account limit.
- Requests with a bearer token the database does not know (expired, signed out, made up): 120 a minute per client
  address, counted before the lookup, so a flood of them stops costing queries. While an address is over it, requests
  from it with a good token are answered `429` too; requests with no token at all are not counted. `GET /api/health`
  (a database query): 60 a minute per client address. `/api/live` is not limited.
- Cloud save writes (`PUT /api/save`): 120 a minute per account, not per address, so players at one school do not
  share it. Reads are not limited.
- The counters behind these limits (client addresses, lower-cased usernames, account ids) live in server memory only,
  never in the database. A counter whose window has ended is removed by a sweep that runs when a request reaches that
  counter's limiter, at most once per window length, so it is gone within two window lengths of its last use while
  requests keep coming; otherwise at the next request or at a restart. Each limiter also holds at most 20,000 keys
  (expired ones are dropped first, then all). Tested in `LimitsUnitTest`.
- WebSockets: 400 in total, 20 per client address, 3 per account. A socket over the total or client cap is closed at
  once with 1013; one over the account cap gets `{"type":"error","code":"too_many_connections"}` and is closed with 1008.
- Time: a connection may be silent for 10 s while the request is read, idle keep-alive connections close after 15 s,
  a WebSocket must authenticate within 5 s (the timer does not close a socket whose authentication is waiting for the
  database) and is closed after 2 minutes without any message. The time to read a body is
  bounded per read, not as a whole: a sender that drips one byte every few seconds is limited by the 128 KB body cap,
  not by a total deadline.
- Messages: at most 60 a second per socket after a burst of 200, as before.

### Client address

`X-Forwarded-For` is a list: each proxy appends the address it saw, and a client can write anything in front. With
`TRUSTED_PROXIES=n` the client is the entry `n` places from the right; with fewer entries than that, or none, the socket
address is used. With `0` (local development) the header is ignored, so it cannot be used to dodge a limit. On Render
the default is 1. **To verify on the host:** the first request that carries the header logs
`X-Forwarded-For has N entries; TRUSTED_PROXIES is H` (a count, never an address). If Render's edge adds more than
one entry (for example a CDN address after the client), set `TRUSTED_PROXIES` to the number of entries added by
proxies, otherwise every client would share one address and one limit.

## Database timeouts and outages

A request that needs the database waits at most 9 s for a pooled connection (connect and login 8 s, query 5 s, socket
10 s), then answers `503 {"error": ..., "code": "db_unavailable"}` with `Retry-After: 5`. The 9 s are for a free Neon
database that suspended after 5 idle minutes and takes several seconds to wake: the first request after a pause waits
for it instead of failing. A real outage fails after the same 9 s. `/api/live` keeps answering `200`.

A WebSocket whose `authenticate` (or `queue`) finds the database unavailable gets
`{"type":"error","code":"db_unavailable","message":"The server could not reach its database. Try again shortly."}`; after
`authenticate` the socket is then closed with **1013** ("try again later", the code also used when the server is
full), after `queue` it stays open.
Retries: reads that are safe to repeat (sign-in lookups, saves, stats, leaderboard, `/api/health`) are retried **once**
after 250 ms, but only when the first attempt failed at once (a stale connection); a wait that already used the pool
timeout is not repeated. Writes are never retried. At startup the migrations are retried up to 8 times with doubling
pauses (0.5 s to 8 s) while the database wakes up; the pool itself starts even when the database is down.

## Migrations

`Migrations` holds ordered, once-only schema changes, recorded in the `schema_version` table (`version`, `name`,
`applied_at`). No library: each migration runs in its own transaction together with its `schema_version` row, under an
advisory lock, so several instances starting together apply it once, and a migration that fails is rolled back and tried
again at the next start. A shipped migration is never edited; add the next number at the end of `Migrations.ALL`.

| Version | What |
| --- | --- |
| 1 | the original tables, `CREATE TABLE IF NOT EXISTS`: a database made by the first releases (which has no `schema_version`) is adopted unchanged |
| 2 | `users.must_change_password` (default false) and `users.recovery_hash` |
| 3 | indexes: `pvp_ratings (season_key, season_rating DESC, updated_at ASC)` for the leaderboard, `sessions (user_id)`, `matches (winner_id)` and `matches (loser_id)` for revoking sessions, deleting an account and the foreign key checks |

If the database is at a newer version than the build, the app starts and logs a warning. The migrations only add
columns and indexes, so an older build still runs on the upgraded database, but it cannot verify Argon2id hashes: every
account that has signed in (or registered) since the upgrade could not sign in on it.

## Logs and metrics

- One line per request: `request method=GET path=/api/health status=200 ms=3.2`. No query string, headers, body, token
  or address; the path is cut at 120 characters and unusual characters become `?`. Each request has an id (header
  `X-Request-Id` and `[id]` in every log line written while it runs); an unexpected error is logged with the stack trace
  and that id, and the `500` body carries it as `requestId`.
- Every `LOG_SUMMARY_SECONDS`: `summary window=60s requests=120 ok=110 4xx=9 5xx=1 errors=1 p99_ms=41.2 max_ms=95.0 sockets=3`
  (requests, status classes, unexpected errors including database outages and failed background tasks, the p99 and
  maximum latency of the interval, open WebSockets). The p99 comes from up to 10 000 sampled requests per interval.
- Render's health check can use `/api/live`, which does not wake the database.

## How it is built

- `RequestLog` (id and log line), `Edge` (helmet headers, Permissions-Policy, CORS, JSON body limit), `Api` (routes), `Errors`
  (JSON error bodies, 503 for the database), `Metrics` (summary).
- `Store` holds all SQL, `Migrations` the schema, `Crypto` the password hashing, token and id code,
  `PasswordPolicy` the password rules, `RateLimiter` and `ClientAddress` the limits.
- `Game` is the WebSocket handler. One scheduled thread owns the queue, the matches and the combatants and runs the
  20 Hz tick. Socket events are handed to it, per socket one after another. Database work for a finished match runs
  on a small pool and returns to the game thread, so it never stalls other matches. A match is marked ended before
  its result is written, so it is finished only once. When the server shuts down, its sockets are closed with 1001 and
  the matches in progress are not decided.
- Writing to a socket can block, so it happens off the game thread, in order for each socket. A client that falls
  behind misses snapshots; one that stops reading is dropped when Tomcat's send times out (about 20 seconds).
- A socket that sends more than 60 messages a second (after a burst of 200), or has 256 waiting, is closed with 1008.

## Differences from the Node backend

- `DATABASE_URL` is always required. There is no embedded database, so `DATABASE_PATH` does nothing.
- Malformed JSON bodies answer 400 and oversized ones 413, as JSON `{"error": ...}` (Express sends an HTML page).
  Unknown routes and wrong methods answer 404 `{"error":"Not found."}`. Unhandled failures answer 500
  `{"error":"Internal server error."}`.
- A save is stored as it was sent, so `5.0` stays `5.0` and whitespace is dropped (JavaScript would write `5`).
  The 96000 character limit is measured on that text.
- A cloud revision above 2147483647 answers 400. Node sent it to Postgres and answered 500.
- At most two password hashes run at the same time, to keep memory in bounds on a small instance.
- Trailing slashes (`/api/me/`) are not routed, and `/ws?x=1` is accepted.
- The 4096 byte WebSocket limit is enforced by Tomcat (close code 1009), not by the `ws` library.
- Passwords are Argon2id and new passwords need 15 characters; the Node backend used scrypt and 10.
