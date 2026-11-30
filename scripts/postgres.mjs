#!/usr/bin/env node
// PostgreSQL backup and restore using the Postgres client in Docker.
//
//   node scripts/postgres.mjs backup --database-url <postgres-url> --output <file.dump>
//   node scripts/postgres.mjs restore --database-url <postgres-url> --input <file.dump> --yes
// Optional for both: --image postgres:18-alpine --network <docker network> --prefix abops
// DATABASE_URL can replace --database-url. Dumps contain accounts, hashes and saves; keep them private.
import { mkdirSync, rmSync, statSync, existsSync } from "node:fs";
import { spawn } from "node:child_process";
import { basename, dirname, isAbsolute, resolve } from "node:path";
import process from "node:process";

const DEFAULT_PREFIX = "abops";
const DEFAULT_IMAGE = "postgres:18-alpine";

function parseArgs(argv, allowed, flags = []) {
  const options = {};
  for (let i = 0; i < argv.length; i += 1) {
    const key = argv[i];
    if (!key.startsWith("--")) throw new Error(`Unexpected argument: ${key}`);
    const name = key.slice(2);
    if (flags.includes(name)) {
      options[name] = true;
      continue;
    }
    if (!allowed.includes(name)) throw new Error(`Unknown option: ${key}`);
    const value = argv[i + 1];
    if (!value || value.startsWith("--")) throw new Error(`Missing value for ${key}`);
    options[name] = value;
    i += 1;
  }
  return options;
}

function databaseUrl(options) {
  const url = options["database-url"] || process.env.DATABASE_URL;
  if (!url) throw new Error("Give the database with --database-url or the DATABASE_URL environment variable.");
  parseTarget(url);
  return url;
}

function parseTarget(url) {
  let parsed;
  try {
    parsed = new URL(url);
  } catch {
    throw new Error("The database URL is not valid. Expected postgres://user:password@host:5432/database");
  }
  if (parsed.protocol !== "postgres:" && parsed.protocol !== "postgresql:") {
    throw new Error("The database URL must start with postgres:// or postgresql://");
  }
  const database = decodeURIComponent(parsed.pathname.replace(/^\//, ""));
  if (!parsed.hostname || !database) throw new Error("The database URL needs a host and a database name.");
  return `${parsed.hostname}${parsed.port ? `:${parsed.port}` : ""}/${database}`;
}

function shellQuote(value) {
  return `'${String(value).replace(/'/g, `'\\''`)}'`;
}

function runClient({ image, prefix, name, url, network, mountDir, command }) {
  const args = ["run", "--rm", "--name", `${prefix}-${name}-${Date.now()}`, "-e", "DATABASE_URL"];
  if (network) args.push("--network", network);
  if (typeof process.getuid === "function") args.push("--user", `${process.getuid()}:${process.getgid()}`);
  args.push("-v", `${mountDir}:/backup`, image, "sh", "-c", command);
  return new Promise((resolvePromise, rejectPromise) => {
    const child = spawn("docker", args, { stdio: "inherit", env: { ...process.env, DATABASE_URL: url } });
    child.on("error", rejectPromise);
    child.on("close", (code) => (code === 0 ? resolvePromise() : rejectPromise(new Error(`docker exited with code ${code}`))));
  });
}

async function main(argv) {
  const [action, ...args] = argv;
  if (action !== "backup" && action !== "restore") {
    throw new Error("Usage: node scripts/postgres.mjs <backup|restore> [options]");
  }
  const restore = action === "restore";
  const options = parseArgs(
    args,
    ["database-url", restore ? "input" : "output", "prefix", "image", "network"],
    restore ? ["yes"] : [],
  );
  const fileOption = restore ? "input" : "output";
  if (!options[fileOption]) {
    throw new Error(
      restore
        ? "Usage: node scripts/postgres.mjs restore --database-url <postgres-url> --input <file.dump> --yes [--image postgres:18-alpine] [--network <docker network>] [--prefix abops]"
        : "Usage: node scripts/postgres.mjs backup --database-url <postgres-url> --output <file.dump> [--image postgres:18-alpine] [--network <docker network>] [--prefix abops]",
    );
  }
  const url = databaseUrl(options);
  const filePath = isAbsolute(options[fileOption]) ? options[fileOption] : resolve(process.cwd(), options[fileOption]);
  if (restore) {
    if (!existsSync(filePath)) throw new Error(`Dump file not found: ${filePath}`);
    const target = parseTarget(url);
    if (!options.yes) {
      throw new Error(`This replaces the contents of ${target} with ${filePath}. Run again with --yes to confirm.`);
    }
    console.log(`Restoring ${filePath} into ${target}`);
    await runClient({
      image: options.image || DEFAULT_IMAGE,
      prefix: options.prefix || DEFAULT_PREFIX,
      name: "pgrestore",
      url,
      network: options.network,
      mountDir: dirname(filePath),
      command: `pg_restore --exit-on-error --clean --if-exists --no-owner --no-privileges --dbname="$DATABASE_URL" /backup/${shellQuote(basename(filePath))}`,
    });
    console.log(`Restore completed into ${target}`);
    return;
  }

  mkdirSync(dirname(filePath), { recursive: true });
  console.log(`Backing up ${parseTarget(url)} to ${filePath}`);
  try {
    await runClient({
      image: options.image || DEFAULT_IMAGE,
      prefix: options.prefix || DEFAULT_PREFIX,
      name: "pgdump",
      url,
      network: options.network,
      mountDir: dirname(filePath),
      command: `pg_dump --format=custom --no-owner --no-privileges --dbname="$DATABASE_URL" -f /backup/${shellQuote(basename(filePath))}`,
    });
  } catch (error) {
    rmSync(filePath, { force: true });
    throw error;
  }
  const size = statSync(filePath).size;
  if (size === 0) {
    rmSync(filePath, { force: true });
    throw new Error("The dump is empty, so it was removed.");
  }
  console.log(`Backup written: ${filePath} (${size} bytes)`);
}

main(process.argv.slice(2)).catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
