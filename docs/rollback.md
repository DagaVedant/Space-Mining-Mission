# Rollout and Rollback Runbook

## Chosen Rollout Method

Current rollout method is **all-at-once from `main`**, with a coordinated backend-first deployment:

1. Merge change set to `main`.
2. Backend deploy starts on Render from `main`.
3. Frontend deploy starts via GitHub Pages workflow from `main`.
4. Post-deploy smoke test runs (`scripts/smoke.mjs`).

This method is simple and matches current platform capabilities. It also requires frontend and backend changes in one release when protocol/storage contracts change.

## Rollback Triggers

- Smoke test failure after deploy.
- Elevated 5xx rates or failed `/api/live`.
- Login/save/PvP regressions reported by users.

## Frontend Rollback (GitHub Pages)

1. Identify last known-good commit on `main`.
2. Revert the bad commit(s) on a new branch.
3. Merge revert to `main`.
4. Wait for Pages workflow to redeploy.
5. Confirm site and smoke checks pass.

## Backend Rollback (Render)

1. Open Render service deploy history.
2. Redeploy the previous known-good image/commit.
3. Confirm `GET /api/health` and `GET /api/live` succeed.
4. If schema changed and is incompatible, execute migration rollback plan before traffic resumes.

## Database Migration Rollback

General rules:

- Prefer additive migrations (new columns/tables) over destructive changes.
- Never deploy irreversible schema changes without tested restore path.

Rollback options:

There are no down migrations in this project (`Migrations.java` only moves forward). The three migrations so far only add tables, columns and indexes, so redeploying an older backend of this version line against the newer schema works: it ignores what it does not know.

1. **Redeploy the previous backend** (Render deploy history). Two things an older build does not do: it does not enforce `users.must_change_password`, and a build from before Argon2id cannot verify the Argon2id hashes written when accounts signed in after the upgrade (those players would have to use their recovery code). Check which builds understand `$argon2id$` before rolling back past that point.
2. **If the schema or data is damaged:** restore the latest good backup to a clean database (`docs/backups.md`; no scheduled backup exists yet) and redeploy a known-good backend against it.

After any DB rollback:

- Validate account login and cloud save read/write.
- Validate PvP rating and match history queries.

## Communication During Rollback

1. Create/update an issue in the repository issues page.
2. Post incident status, mitigation step, and ETA.
3. Link postmortem after closure.
