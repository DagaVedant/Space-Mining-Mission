# Architecture and Operations Decisions

All entries below are **proposed, owner to confirm**.

## Item 20: WAF and DDoS posture (proposed, owner to confirm)

Use provider edge protections plus rate limits already in backend, and add explicit WAF rules only if abuse volume increases.

Why:

- Current scale is small and cost-sensitive.
- Existing provider edge (GitHub/Render/Cloudflare path) gives baseline protection.
- Backend already has route-level limits.

## Item 21: Penetration testing cadence (proposed, owner to confirm)

Run a lightweight annual external pentest and an additional pentest after major auth/session architecture changes.

Why:

- Account data and PvP records justify periodic third-party testing.
- Annual cadence balances risk and budget.

## Item 67: Disaster recovery target (proposed, owner to confirm)

Define DR targets as RPO <= 24h and RTO <= 4h, backed by automated backups plus a quarterly restore drill.

Status: **not in place.** No automated backup runs and no restore drill is scheduled. One local drill of the scripts was done (`docs/backups.md`); the owner steps are listed there.

Why:

- Fits expected user impact and small-team operations.
- Can be achieved with routine snapshots and documented runbooks.

## Item 68: Replication and read scaling (proposed, owner to confirm)

No replica/shard now. Add a read replica when sustained DB CPU or latency exceeds agreed thresholds.

Why:

- Current workload is likely write-light and single-region.
- Avoids premature operational complexity.

## Item 70: Reverse proxy and edge strategy (proposed, owner to confirm)

Keep current provider edge path and document trusted proxy headers explicitly in backend config and runbooks.

Why:

- Existing deployment already passes through edge providers.
- Explicit header policy reduces ambiguity for logging/rate limits.

## Item 72: Queue and DLQ strategy (proposed, owner to confirm)

No queue/DLQ now. Introduce queue + dead-letter handling only when async workflows are added (email, webhooks, batch jobs).

Why:

- Current app is synchronous request/response.
- Queue stack adds cost and operational burden without current need.

## Item 81: Product analytics policy (proposed, owner to confirm)

Keep analytics off by default for now. Revisit only with a privacy-first, minimal event set and explicit policy update.

Why:

- Reduces privacy surface and consent complexity.
- Matches current implementation that avoids analytics SDKs.
