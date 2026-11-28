#!/usr/bin/env node
// Restores a dump made by backup-postgres.mjs into a database, using the Postgres client in Docker.
// It drops and recreates the objects the dump contains (--clean), so it needs --yes, and it prints the target first.
// Restore into a NEW, empty database to check a backup; never point it at the live database by accident.
//
//   node scripts/restore-postgres.mjs --database-url <postgres-url> --input <file.dump> --yes
//        [--image postgres:18-alpine] [--network <docker network>] [--prefix abops]
import { existsSync } from "node:fs";
import { basename, dirname, isAbsolute, resolve } from "node:path";
import process from "node:process";
import { DEFAULT_IMAGE, DEFAULT_PREFIX, databaseUrl, parseArgs, parseTarget, runClient, shellQuote } from "./pg-common.mjs";

async function main() {
  const options = parseArgs(process.argv.slice(2), ["database-url", "input", "prefix", "image", "network"], ["yes"]);
  if (!options.input) {
    throw new Error("Usage: node scripts/restore-postgres.mjs --database-url <postgres-url> --input <file.dump> --yes [--image postgres:18-alpine] [--network <docker network>] [--prefix abops]");
  }
  const url = databaseUrl(options);
  const inputPath = isAbsolute(options.input) ? options.input : resolve(process.cwd(), options.input);
  if (!existsSync(inputPath)) throw new Error(`Dump file not found: ${inputPath}`);
  const target = parseTarget(url);
  if (!options.yes) {
    throw new Error(`This replaces the contents of ${target} with ${inputPath}. Run again with --yes to confirm.`);
  }

  console.log(`Restoring ${inputPath} into ${target}`);
  await runClient({
    image: options.image || DEFAULT_IMAGE,
    prefix: options.prefix || DEFAULT_PREFIX,
    name: "pgrestore",
    url,
    network: options.network,
    mountDir: dirname(inputPath),
    // exits non-zero on any error, so a partly restored database is reported as a failure
    command: `pg_restore --exit-on-error --clean --if-exists --no-owner --no-privileges --dbname="$DATABASE_URL" /backup/${shellQuote(basename(inputPath))}`,
  });
  console.log(`Restore completed into ${target}`);
}

main().catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
