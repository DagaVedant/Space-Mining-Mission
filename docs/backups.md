# Postgres Backups and Restore Drills

## Status

- **No scheduled backup is running.** Nothing in this repository or on Render, Neon or GitHub takes backups on a
  schedule. Until the owner sets one up (see "Owner actions" below) the only copies of the data are the ones the
  database provider keeps itself, and this repository does not know how long those are kept.
- The scripts below were tested once, locally, against Postgres 16 (see "Restore drill record"). They have **not** been
  run against the live Neon database, which is Postgres 18.

## Scripts

`scripts/backup-postgres.mjs` and `scripts/restore-postgres.mjs` (Node 22, built-ins only; they share
`scripts/pg-common.mjs`) run `pg_dump` and `pg_restore` inside a Postgres client container, so no Postgres client has
to be installed. Docker is required.

- The default client image is `postgres:18-alpine` (the live server is Postgres 18). Use a client of the same major
  version as the server or newer; `--image` overrides it.
- The database URL goes in with `--database-url` or the `DATABASE_URL` environment variable. It is handed to the
  container through the environment, not the command line, so the password does not show in a process list. Messages
  print `host:port/database` only.
- `--network <docker network>` lets the client container reach a database that runs in another container.
  `--prefix` (default `abops`) is the prefix of the container name.
- The backup is a `pg_dump --format=custom` file. If `pg_dump` fails the partial file is deleted; an empty file is
  removed and reported as a failure.
- The restore uses `pg_restore --exit-on-error --clean --if-exists`: it drops and recreates the objects in the dump.
  It refuses to run without `--yes` and prints the target first. **Restore into a new, empty database to check a
  backup.** A restore over the live database is a deliberate act: see `docs/rollback.md`.

```bash
node scripts/backup-postgres.mjs --database-url "$DATABASE_URL" --output ./private-backups/ab-$(date +%Y%m%d-%H%M%S).dump
node scripts/restore-postgres.mjs --database-url "$RESTORE_TEST_URL" --input ./private-backups/ab-20261127-120000.dump --yes
```

## Restore drill record

Done once, locally, on 2026-11-27. This is what was run, not a statement about production.
This historical drill used the pre-removal schema; migration 4 now drops its PvP-only tables.

- Source: Postgres 16 (`postgres:16-alpine`) in a container, the application's own schema (3 migrations) after a real
  backend had created it, plus 200 generated users, 300 sessions, 100 saves (with non-ASCII text and an escaped
  quote), 200 stat and rating rows and 150 matches on top of the rows the test runs had left.
- Client: `--image postgres:16-alpine` (the override, to match the Postgres 16 server; the default is 18).
- Backup of the source database: 30,661 bytes. Restore into a second, empty database on the same server.
- Compared with `count(*)` and an md5 over every row (`table::text` ordered by key) for `users`, `sessions`,
  `saves`, `player_stats`, `matches`, `pvp_ratings` and `schema_version`, and the number and names of the indexes and
  foreign keys:

  | | source | restored |
  | --- | --- | --- |
  | users | 201 rows | 201, same md5 |
  | sessions | 301 | 301, same md5 |
  | saves | 101 | 101, same md5 |
  | player_stats | 201 | 201, same md5 |
  | matches | 150 | 150, same md5 |
  | pvp_ratings | 201 | 201, same md5 |
  | schema_version | 3 | 3, same md5 |
  | indexes / foreign keys | 12 / 6 | 12 / 6, same names |

  The save with `cafe` (with an acute accent), a snowman and an escaped quote read back byte for byte.
- Checks of the scripts: a wrong password makes the backup fail with a non-zero exit and leaves no dump file; a restore
  without `--yes` does nothing; a missing URL, a non-Postgres URL and a missing dump file give a clear message.
- What this does not show: a drill against Postgres 18 or Neon, a backup of a large database, restoring from storage
  that the owner has not set up yet, or that a backup taken on a schedule exists.

## Security and storage

- A dump contains every account, password hash, recovery-code hash and cloud save. Never commit one, never upload one
  as a CI artifact, never put one in public storage.
- Keep dumps in private, encrypted storage with a retention rule, readable only by the operators.
- Delete restore-test databases when the check is done.

## Owner actions needed

Backups happen only after the owner does all of this (none of it is done):

1. Create private, encrypted storage for dumps (a bucket or a drive that is not public).
2. Schedule `scripts/backup-postgres.mjs` against the Neon database (a private cron runner, or Neon's own backup or
   point-in-time restore feature if the plan has it), with the Postgres 18 client image.
3. Decide how long dumps are kept and delete older ones.
4. Run a restore drill against the real backup into a new empty database, and write the date and result below.
5. Repeat the drill on a schedule (for example every quarter) and after any provider or Postgres version change.
