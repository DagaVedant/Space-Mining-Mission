-- Forces a password change after a compromise, and signs the account(s) out everywhere.
-- Run by the owner against the production database. Nothing in the app calls this.
--
--   One account:   psql "$DATABASE_URL" -v username=some_player -f scripts/force-password-change.sql
--   Every account: psql "$DATABASE_URL" -v username='*'          -f scripts/force-password-change.sql
--
-- What it does, in one transaction:
--   1. must_change_password = TRUE: the account can still sign in, but every route except changing the password
--      (and signing out) answers 403 {"code": "password_change_required"}, and so does the WebSocket, until the
--      player has chosen a new password with POST /api/auth/password. The old password is needed for that call.
--   2. Deletes every session of the account(s), so nobody stays signed in with a stolen token.
--   3. Clears the recovery code: someone who held the password could have made a recovery code of their own.
--      After the forced change the player makes a new one (POST /api/auth/recovery-code).
-- It prints how many accounts and sessions it touched. Run it with -v ON_ERROR_STOP=1 to stop at the first error.
-- It does not delete saves, ratings or matches.

\set ON_ERROR_STOP on
\if :{?username}
\else
  \echo 'Set the username: psql ... -v username=some_player -f scripts/force-password-change.sql   (or username=* for everyone)'
  -- fails with a non-zero exit status (ON_ERROR_STOP) so a mistyped call cannot look like success
  DO $$ BEGIN RAISE EXCEPTION 'username is not set'; END $$;
\endif

BEGIN;

WITH hit AS (
  UPDATE users
     SET must_change_password = TRUE, recovery_hash = NULL
   WHERE :'username' = '*' OR username = :'username'
  RETURNING id
), gone AS (
  DELETE FROM sessions WHERE user_id IN (SELECT id FROM hit) RETURNING 1
)
SELECT (SELECT count(*) FROM hit) AS accounts_marked, (SELECT count(*) FROM gone) AS sessions_deleted;

COMMIT;
