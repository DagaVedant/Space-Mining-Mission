# Capacity and Load Test (Historical Baseline)

Measured on one developer machine on 2026-11-27 with `scripts/load.mjs` and the real backend container
(`backend/Dockerfile`), limited to **0.1 CPU and 512 MB** (`docker run --cpus 0.1 --memory 512m`), which is what
Render's smallest plans give. The database was a local Postgres 16 container, so there is no network or TLS delay to a
hosted database. This run predates removal of PvP; leaderboard rows below are historical and are not an available
route in the current service. Treat the numbers as the size of the problem, not as a promise for the live service.

## Results

All times are in milliseconds. "Errors" are 5xx answers, timeouts and connection errors. Traffic mix of every player:
15% sign-in, 20% `/api/health`, 30% leaderboard, 15% save read, 20% save write.

### Normal use: 5 players, 1.5 s between requests, 40 s

126 requests, **0 errors**.

| route | requests | p50 | p95 | p99 |
| --- | --- | --- | --- | --- |
| GET /api/health | 29 | 14 | 100 | 101 |
| GET /api/pvp/leaderboard (retired) | 36 | 15 | 153 | 1433 |
| GET /api/save | 19 | 15 | 101 | 101 |
| POST /api/auth/login | 10 | 1090 | 3229 | 3229 |
| PUT /api/save | 32 | 23 | 102 | 137 |

### Heavy: 10 players, 0.5 s between requests, 30 s

222 requests (6.3 per second), 1 error (a sign-in answered `503 busy`).

| route | requests | p50 | p95 | p99 |
| --- | --- | --- | --- | --- |
| GET /api/health | 40 | 146 | 714 | 1257 |
| GET /api/pvp/leaderboard (retired) | 72 | 271 | 1838 | 2060 |
| GET /api/save | 42 | 263 | 1654 | 1855 |
| POST /api/auth/login | 25 (24 ok) | 4710 | 6790 | 6937 |
| PUT /api/save | 43 | 228 | 1763 | 1904 |

### What limits it

- One Argon2id hash (19 MiB, 2 passes, 1 lane, unchanged) is about 80 ms of CPU, which is **about 0.8 s** of
  wall time at 0.1 CPU. The server can do roughly one sign-in or registration a second, and while it does, every other
  request is slower too. Under the heavy mix sign-ins queue for seconds.
- Start-up at this size takes **105 to 130 s** (Spring and JVM start-up), and the first two database connections can
  time out while the JVM is starved (the migrations retry, now up to 8 times, about 30 s of waiting).
- Heavy use of sign-in is rare in a real game; the per-address limit of 12 sign-in style requests a minute also keeps
  one address from using the whole capacity.

### Changes made because of the test

- Sign-in queue bound (`Crypto.MAX_WAITING`): at most 6 requests wait for a hash slot, more get `503 busy` at once. In
  a flood of 260 simultaneous sign-ins for 20 s (address limit raised for the test) the version without the bound
  gave 8 successes, 167 `503` and 199 client timeouts at 30 s; with the bound 9 successes, 445 `503` and 9 timeouts.
  `/api/live` answered slowly (a probe timed out after 10 s) **in both**: the CPU is the limit, not the threads.
- Migration retry window longer (8 tries, pauses capped at 8 s), after a container with too little CPU gave up at
  start-up with the old 6 tries.

### Tried and not kept

- One hash slot instead of two on a single CPU: no clear gain for the other routes (save write p50 223 to 397 ms,
  against 228 ms with two slots in the final run), and sign-ins finished less often (12 and 15 successes in 30 s
  against 20 to 24), so it stayed at two.
- A larger young generation (`-Xms160m -Xmn128m`): over start-up plus 12 sequential sign-ins the number of garbage
  collection pauses fell from 77 (about 12 s in total) to 7 (about 4.6 s), but the load test showed no clear gain, so
  `JAVA_TOOL_OPTIONS` is unchanged. At this CPU size each pause of a 19 MiB hash's data costs 0.4 to 1 s.
- `-XX:TieredStopAtLevel=1`: the server started in about 60 s instead of 120 s, but a sign-in took about 1.2 s instead
  of 0.8 s. The owner can consider it if start-up matters more than sign-in speed.
- Lower Argon2id settings: not done. The parameters stay at 19 MiB, t=2, p=1.

## What the owner should do

- If sign-in or wake-up time matters, move the Render service to a plan with more CPU. Nothing in the code can make
  one hash faster without weakening it.
- Run `node scripts/load.mjs http://127.0.0.1:3001` against a local server again after changes (start it with
  `BREACH_CHECK=off AUTH_LIMIT_PER_MINUTE=100000 HEALTH_LIMIT_PER_MINUTE=100000 SAVE_LIMIT_PER_MINUTE=100000`; the
  health and save limits are new since the figures above were taken). The script refuses any address that is not this
  machine.
- This was **not** run against the live service or a hosted database and must not be run against production (it
  creates accounts and signs in repeatedly).

## Render health check (owner note)

`render.yaml` sets `healthCheckPath: /api/live`. That endpoint does not use the database, so a database outage or a slow
Neon wake-up does not make Render restart a healthy server. **This takes effect after deploy**, and only if Render
applies the blueprint to the existing service. In the Render dashboard open the service, Settings, Health Check Path
and make sure it reads `/api/live`; if it shows `/api/health` or is empty, change it and save.
