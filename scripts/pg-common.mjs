// Shared by backup-postgres.mjs and restore-postgres.mjs: argument parsing and running the Postgres client in Docker.
import { spawn } from "node:child_process";
import process from "node:process";

export const DEFAULT_PREFIX = "abops";
export const DEFAULT_IMAGE = "postgres:18-alpine";

/** Parses --name value pairs (and the flags listed in `flags`, which take no value). */
export function parseArgs(argv, allowed, flags = []) {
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

/** The database URL from --database-url or the DATABASE_URL environment variable. */
export function databaseUrl(options) {
  const url = options["database-url"] || process.env.DATABASE_URL;
  if (!url) throw new Error("Give the database with --database-url or the DATABASE_URL environment variable.");
  parseTarget(url);
  return url;
}

/** host:port/database of a connection URL, without the user or password, for messages. */
export function parseTarget(url) {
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

/**
 * Runs the Postgres client image with one shell command. The URL goes in through the environment, not the command
 * line, so the password does not show in a process list. A Docker network name lets the container reach another
 * container; with a database on this machine use --network host (Linux) or host.docker.internal in the URL.
 */
export function runClient({ image, prefix, name, url, network, mountDir, command }) {
  const args = ["run", "--rm", "--name", `${prefix}-${name}-${Date.now()}`, "-e", "DATABASE_URL"];
  if (network) args.push("--network", network);
  // files written into the mounted folder belong to the caller, not to root (not available on Windows)
  if (typeof process.getuid === "function") args.push("--user", `${process.getuid()}:${process.getgid()}`);
  args.push("-v", `${mountDir}:/backup`, image, "sh", "-c", command);
  return new Promise((resolvePromise, rejectPromise) => {
    const child = spawn("docker", args, { stdio: "inherit", env: { ...process.env, DATABASE_URL: url } });
    child.on("error", rejectPromise);
    child.on("close", (code) => (code === 0 ? resolvePromise() : rejectPromise(new Error(`docker exited with code ${code}`))));
  });
}

/** Single quotes for a value placed in a sh command; the file names here come from the caller, never from a dump. */
export function shellQuote(value) {
  return `'${String(value).replace(/'/g, `'\\''`)}'`;
}
