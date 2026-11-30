# Asteroid Breaker

An asteroid mining tycoon and space shooter, playable in the browser. Choose **PvP** for a live dogfight or **Play against AI** for the mining campaign.

Play: https://dagavedant.github.io/Space-Mining-Mission/


## How to play

- WASD to thrust (you drift, so plan your stops), mouse to aim, hold left click to fire.
- Break rocks. Large rocks split into smaller ones, and every rock drops ore.
- Fly over ore to collect it (the magnet upgrade widens the pickup range).
- Press E at the home station to dock: sell ore, repair, refuel, buy upgrades, take contracts.
- Ore prices move with the market, so watch for shortages and booms.
- Pirates steal cargo and flee. Shoot them to get it back. Faster, denser asteroid traffic, stronger black holes and gravity-pulling planets add hazards; being pulled into a planet destroys your ship.
- Earn each sector's goal to open the warp gate. Six sectors include new pirate classes and a final Dreadnought encounter.
- Each sector also has a required objective; meet both it and the earnings quota to unlock the gate. Objective completion grants a credit bonus.
- Upgrade hull capacity and regeneration, sprint fuel recharge, shields, ore scanning and refining. Mining drones target valuable ore faster. Select unlocked pilots and ship skins, and complete rotating daily quests.
- Q fires a pulse that clears enemy shots and shoves rocks, then recharges.
- Some rocks are special: volatile ones explode and chain, crystals pay extra if you hit the glowing point, dense cores shrug off light hits, and comets are fast and rich. Breaking rocks in quick succession builds a streak that drops extra ore.
- Later sectors and deeper expeditions add shielded gunships (flank them), mine layers, scavengers that race you to loose ore, and elite pirates.
- The campaign gives you three ships. Losing one costs a salvage fee and your cargo; losing the third before you beat the Dreadnought is game over, and a new campaign starts (the Company and any expedition under way are kept). After you win, free play has no limit.
- Esc pauses, M mutes. The settings menu supports key rebinding, aim sensitivity, volume, screen shake, reduced motion, HUD scaling and an optional launch tutorial. Settings and AI progress save locally; campaign progress syncs to your account when signed in.
- Touch controls support movement, aiming/firing and boosting on mobile layouts. Landscape orientation is recommended.
- A small round map in the bottom-right corner marks gravity wells, planets, pirates, salvage sites and the warp gate. Pirates and the Dreadnought show visual attack warnings; sector debriefs recap mining, combat, damage and hazard alerts.
- Find two fixed salvage sites in every sector. Recover wrecks, caches and relics for one-time credits; six discoveries unlock the Voidglass skin. Open the Log button on the contracts panel to review your collection. Sites are optional and never block sector progression.
- PvP requires an account and an available backend service. Choose casual or seasonal ranked matchmaking, see live connection quality, review your rating and the top three pilots, and rematch after each match.

## Expeditions and the Company

Expeditions open after you clear sector 2. Each one starts with its own money, upgrades and cargo, so your campaign is never touched. Depths get harder and richer without limit, with a mid-boss every third depth and a Dreadnought every sixth. After each depth you pick one of three perks, then push on or extract.

Extracting turns the run's earnings into Claims; losing the ship banks only 40%. Claims buy permanent Company upgrades, and milestones pay out once when a run ends. The Outpost upgrade earns Claims while you are away, for up to eight hours.

## Development

```
cd frontend
npm install
npm run dev
npm test
npm run build
```

Stack: Phaser 3, TypeScript, Vite, Vitest. Asteroids, hazards, effects and environments are drawn procedurally; the four original player-ship skins are crisp-edged SVG assets. All sound is synthesized. Pushing to `main` deploys to GitHub Pages.

## Backend

The backend provides account authentication, versioned cloud saves, casual and ranked PvP matchmaking, authoritative 1v1 combat, seasonal ratings, a leaderboard, and persistent PvP records. The frontend keeps localStorage saves for offline play and migrates existing v1-v4 saves to v5; signed-in saves sync with the backend. Deploy the backend before (or with) a frontend that writes a new save version, and note that a tab still running an older build cannot read a newer cloud save until it is reloaded.

It is written in Java 21 with Spring Boot and needs Postgres. With Docker, nothing else has to be installed:

```sh
cd backend
docker compose up --build
```

[`backend/README.md`](backend/README.md) covers running without Docker, tests and configuration. The earlier Node version is kept on the `node-backend` branch.

### Deploying on Render

[`render.yaml`](render.yaml) describes the web service. In the Render dashboard choose New, then Blueprint, pick this repository and enter `DATABASE_URL` when asked. Pushes to `main` redeploy it.

The database is Postgres on [Neon](https://neon.com), created through the Vercel Marketplace (resource `asteroid-breaker-db`). Use its unpooled connection string. The free plan limits monthly compute hours.

On Render's free plan a service sleeps after 15 idle minutes, and the next request waits for a start. To avoid that, the server requests its own public `/api/live` every 2 minutes (`KeepAwake.java`; `KEEP_AWAKE=off` disables it). This uses about 744 of the 750 free instance hours a workspace gets each month, so do not run a second free web service beside it. It still has to start after a deploy or a restart by Render. In a local test with the container limited to 0.1 CPU and 512 MB (what that plan gives) the server took between 105 and 130 seconds to start answering, mostly JVM and Spring start-up; the smoke test is sized with that in mind (it polls `/api/live` every 5 s for up to 5 minutes, and treats 502, 503, 504 and connection errors as "still starting"; a 404 or a wrong 200 answer fails at once), but a wake can still take longer than a visitor waits. `render.yaml` sets `autoDeployTrigger: checksPass`, so Render deploys a push only after its CI checks pass. Sign-in costs about 0.8 s at that size (see `docs/capacity.md`).

It can also run on any persistent host with `docker compose -f backend/compose.yaml up --build`.

To connect the GitHub Pages frontend, set the repository Actions variables `VITE_API_URL` and `VITE_WS_URL` to the backend HTTPS and WSS base URLs. The Pages workflow injects these at build time; without them, AI play remains available and online features report that the backend is unavailable. GitHub Pages cannot send security headers such as `frame-ancestors`, so the page guards itself instead: inside a frame (`window.top !== window.self`) it does not start the game or read the saved session, and shows a link that opens the game in its own tab (`frontend/src/frame.ts`).

## CI/CD and Operations

`main` and pull requests to `main` run CI in `.github/workflows/pages.yml`:

- Frontend lint, tests, and production build.
- Backend Maven build and tests with a Postgres service container, a `docker build` of `backend/Dockerfile` (the image Render builds), the tests of `scripts/smoke.mjs` (`node --test scripts/smoke.test.mjs`), then the built jar is started and `scripts/e2e.mjs` runs against it (register, save, ranked match, recovery, delete).
- Secret scanning via gitleaks.
- Dependency audit step (`dependency-review-action` on PRs, `npm audit` on pushes).

The scans (gitleaks, dependency audit) show a red check when they find something but do not hold back the site; the frontend and backend jobs do. On a push (or a manual run) of `main`, once those two jobs pass, the workflow deploys to GitHub Pages with the same `VITE_API_URL` and `VITE_WS_URL` build variables as before, then runs a read-only smoke test (`scripts/smoke.mjs`) against:

- `SITE_URL` (the deployed Pages URL from the deploy step)
- the API, taken from `API_LIVE_URL` if set, else from `VITE_API_URL` plus `/api/live`. With neither set the step prints that it checked nothing (a warning) and does not fail.

Scheduled uptime checks run every 6 hours in `.github/workflows/uptime.yml`. They use the same script; the site address defaults to this repository's Pages address and the API address to the variables above, so a repository with none of the optional variables set still passes (the API part is reported as not checked).

Local tools in `scripts/`: `e2e.mjs` (end-to-end test of a running backend), `load.mjs` (load test), `smoke.mjs`, `backup-postgres.mjs` and `restore-postgres.mjs`. `e2e.mjs` and `load.mjs` create accounts and refuse any address that is not this machine. Start the server for them with `BREACH_CHECK=off` and `AUTH_LIMIT_PER_MINUTE=200` (for `load.mjs` use `AUTH_LIMIT_PER_MINUTE=100000 HEALTH_LIMIT_PER_MINUTE=100000 SAVE_LIMIT_PER_MINUTE=100000`, or the per-address and per-account limits answer 429).

### Actions variables

None is required for CI to pass. Set them to turn the checks on:

- `VITE_API_URL`, `VITE_WS_URL`: build-time backend addresses for the deployed frontend (and the source of the API address for the smoke test and uptime checks).
- `API_LIVE_URL`: optional, overrides the `.../api/live` address derived from `VITE_API_URL`.
- `UPTIME_SITE_URL`, `UPTIME_API_LIVE_URL`: optional, override the addresses of the scheduled uptime check.

### Coordinated frontend/backend releases

When frontend and backend changes alter data shape, save version behavior, auth/session behavior, or API contracts, deploy them together in one release window. Current rollout method is backend first, then frontend, then smoke verification.

## Runbooks and Docs

- Staging setup: `docs/staging.md`
- Rollout and rollback: `docs/rollback.md`
- Backups and restore drills: `docs/backups.md`
- Capacity, load test results and the Render health check note: `docs/capacity.md`
- Architecture/ops decisions (proposed): `docs/decisions.md`
- Cost estimate and alert setup: `docs/costs.md`
- Incident process/template: `docs/incidents.md`, `docs/postmortem-template.md`
- Legal and naming notes: `docs/legal.md`
- Custom domain steps: `docs/custom-domain.md`
