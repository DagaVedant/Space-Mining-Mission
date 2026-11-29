# Cost Estimate and Spend Alerts

## Current Monthly Estimate (proposed baseline)

This project is currently configured around free tiers where available.

- GitHub Pages frontend: $0 (within GitHub limits).
- Render web service (free): $0 direct spend. The server keeps itself awake (see the README), which uses about 744 of the workspace's 750 free instance hours a month; when they run out, Render suspends every free web service until the next month.
- Managed Postgres (Neon via Vercel integration): depends on owner plan/tier.
- Monitoring workflows (GitHub Actions): low usage, but not zero.

Estimated direct spend right now: **$0-$20/month**, depending on database plan and any paid upgrades.

## Uptime Check Effect on Free-Tier Hours

Scheduled uptime checks run every 6 hours (4 runs/day). The web service is already awake all month, so they add no Render hours. Requests that read the database (such as `/api/health`) wake Neon, whose free plan has 100 compute hours a month, so keep frequent checks on `/api/live`.

## Exact Spend Alert Setup Steps

## Render

1. Open Render dashboard.
2. Go to `Billing` -> `Usage`.
3. Create usage/spend alert thresholds (for example 50%, 80%, 100% of budget).
4. Add alert recipients (email/notification channel).
5. Confirm alerts by triggering a test threshold if available.

## Neon

1. Open Neon console.
2. Go to project `Usage` and `Billing`.
3. Set usage/spend alerts at staged thresholds.
4. Ensure owner email and team recipients are configured.
5. Verify the alert policy is attached to the production project.

## GitHub Actions

1. Open GitHub repository `Settings`.
2. Open `Billing and plans` for Actions usage.
3. Set spending limit and budget alerts for Actions if available on your plan.
4. Add notification recipients.

## Owner Actions Needed

- Confirm actual selected provider plans and adjust estimate.
- Set all three alert channels (Render, Neon, GitHub).
- Record chosen monthly budget in this document once finalized.
