# Incident Process

Use this short process whenever production availability, data integrity, or player login/save flows are degraded.

## 1) Detect and declare

- Trigger sources: failing uptime workflow, smoke test failure, user reports.
- Open a tracking issue immediately on the repository issues page.
- Assign an incident owner.

## 2) Stabilize

- Stop further deploys.
- Use `docs/rollback.md` if rollback criteria are met.
- Keep status updates in the incident issue at regular intervals.

## 3) Recover

- Verify `GET /api/live` and `GET /api/health`.
- Verify login and cloud save paths.
- Confirm frontend availability.

## 4) Review

- Publish a postmortem within 3 business days using `docs/postmortem-template.md`.
- Record corrective actions with owners and due dates.

## 5) Track follow-through

- Keep remediation tasks as linked issues until complete.
- Update this runbook if a gap is found during an incident.
