#!/usr/bin/env node
// Writes a compressed dump (pg_dump custom format) of one database to a file, using the Postgres client in Docker.
// The dump holds every account, hash and save: keep it private, never commit it. See docs/backups.md.
//
//   node scripts/backup-postgres.mjs --database-url <postgres-url> --output <file.dump>
//        [--image postgres:18-alpine] [--network <docker network>] [--prefix abops]
//
// --image must have the same major version as the server (or newer). DATABASE_URL can be used instead of --database-url.
import { mkdirSync, rmSync, statSync } from "node:fs";
import { basename, dirname, isAbsolute, resolve } from "node:path";
import process from "node:process";
import { DEFAULT_IMAGE, DEFAULT_PREFIX, databaseUrl, parseArgs, parseTarget, runClient, shellQuote } from "./pg-common.mjs";

async function main() {
  const options = parseArgs(process.argv.slice(2), ["database-url", "output", "prefix", "image", "network"]);
  if (!options.output) {
    throw new Error("Usage: node scripts/backup-postgres.mjs --database-url <postgres-url> --output <file.dump> [--image postgres:18-alpine] [--network <docker network>] [--prefix abops]");
  }
  const url = databaseUrl(options);
  const outputPath = isAbsolute(options.output) ? options.output : resolve(process.cwd(), options.output);
  mkdirSync(dirname(outputPath), { recursive: true });

  console.log(`Backing up ${parseTarget(url)} to ${outputPath}`);
  try {
    await runClient({
      image: options.image || DEFAULT_IMAGE,
      prefix: options.prefix || DEFAULT_PREFIX,
      name: "pgdump",
      url,
      network: options.network,
      mountDir: dirname(outputPath),
      // pg_dump writes to the file itself (-f) so a failure cannot leave a half-written dump looking complete
      command: `pg_dump --format=custom --no-owner --no-privileges --dbname="$DATABASE_URL" -f /backup/${shellQuote(basename(outputPath))}`,
    });
  } catch (error) {
    rmSync(outputPath, { force: true });
    throw error;
  }
  const size = statSync(outputPath).size;
  if (size === 0) {
    rmSync(outputPath, { force: true });
    throw new Error("The dump is empty, so it was removed.");
  }
  console.log(`Backup written: ${outputPath} (${size} bytes)`);
}

main().catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
