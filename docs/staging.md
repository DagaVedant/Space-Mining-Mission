# Staging Environment Setup

This document is configuration-only and does not create cloud resources.

## Goal

Provide a safe place to validate backend and frontend changes together before production.

## Recommended Topology

- Frontend staging: GitHub Pages from a dedicated `staging` branch (or a separate repo Pages site).
- Backend staging: separate Render web service.
- Database staging: separate Postgres instance and credentials.
- Secrets/vars: distinct staging values; never reuse production credentials.

## Required Staging Configuration

### GitHub repository variables

- `VITE_API_URL`: staging backend HTTPS URL (for frontend build).
- `VITE_WS_URL`: staging backend WSS URL.
- `API_LIVE_URL`: staging live-check endpoint URL for post-deploy smoke test (example: `https://staging-api.example.com/api/live`).
- `UPTIME_SITE_URL`: staging site URL if you want scheduled checks to target staging.
- `UPTIME_API_LIVE_URL`: staging API live endpoint for scheduled checks.

### Render service configuration (staging backend)

- `ALLOWED_ORIGINS`: staging frontend URL.
- `DATABASE_URL`: staging database URL.
- `KEEP_AWAKE`: `off`. **Required.** The server requests its own `/api/live` every 2 minutes so Render's free plan never puts it to sleep, which keeps it running about 744 hours a month. A Render workspace has 750 free instance hours a month, so two always-on free services (production and staging) use about 1488 and both get suspended until the month ends. With `KEEP_AWAKE=off` staging sleeps after 15 idle minutes like any free service and the first request wakes it (about 2 minutes, see the README).
- Service name suggestion: `asteroid-breaker-api-staging`.

### Database

- Use a dedicated staging Postgres instance.
- Keep schema migration order identical to production.
- Never point staging to production data unless formally approved and sanitized.

## Deployment Sequence (staging)

1. Deploy backend staging change first.
2. Deploy frontend staging change second.
3. Run smoke checks against staging URLs (`scripts/smoke.mjs`).
4. Run manual sanity checks for login, save sync, and PvP queue path.

## Owner Actions Needed

- Create the staging resources (Pages target, Render service, Postgres instance).
- Add the staging variables and secrets in GitHub and Render.
- Decide whether uptime checks should monitor production only, or production plus staging.
