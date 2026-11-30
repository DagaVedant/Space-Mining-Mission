#!/usr/bin/env node
// Load test of the real server over HTTP: sign-in (Argon2id), health, leaderboard and cloud-save traffic from several
// simulated players at once. Node built-ins only (Node 22 or newer).
//
//   node scripts/load.mjs [http://127.0.0.1:3001] [--users 10] [--seconds 30] [--think-ms 500]
//
//   --users     simulated players, each with its own account (default 10)
//   --seconds   how long the traffic runs (default 30)
//   --think-ms  pause of each player between requests (default 500; 0 sends as fast as the server answers)
//
// Like e2e.mjs it REFUSES any address that is not this machine, because it creates accounts and signs in a lot.
// Start the server with BREACH_CHECK=off and high AUTH_LIMIT_PER_MINUTE, HEALTH_LIMIT_PER_MINUTE and
// SAVE_LIMIT_PER_MINUTE (for example 100000 each): with the defaults (12, 60 and 120 a minute) the limits answer 429
// almost at once, which is the limit working, not a load result.
// It prints, for each route, the number of requests, the errors (5xx, timeouts and connection errors count as errors;
// 429 is shown on its own) and the 50th, 95th and 99th percentile and maximum of the response time in milliseconds.
// The exit code is 1 when there was any error. Accounts are deleted again at the end.
import { randomBytes } from "node:crypto";
import process from "node:process";
import { pathToFileURL } from "node:url";
import { localBaseUrl, validSave } from "./e2e.mjs";

const REQUEST_TIMEOUT_MS = 20_000;
const SETUP_TIMEOUT_MS = 120_000;

/** The value at percentile p (0 to 100) of the numbers, by the nearest-rank method; 0 for no numbers. */
export function percentile(values, p) {
  if (values.length === 0) return 0;
  const sorted = [...values].sort((a, b) => a - b);
  return sorted[Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1))];
}

function parseOptions(argv) {
  const options = { users: 10, seconds: 30, thinkMs: 500, url: process.env.LOAD_BASE_URL ?? "http://127.0.0.1:3001" };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    const number = (name) => {
      const value = Number(argv[i + 1]);
      if (!Number.isFinite(value) || value < 0) throw new Error(`${name} needs a number`);
      i += 1;
      return value;
    };
    if (arg === "--users") options.users = Math.max(1, Math.floor(number(arg)));
    else if (arg === "--seconds") options.seconds = Math.max(1, number(arg));
    else if (arg === "--think-ms") options.thinkMs = number(arg);
    else if (arg.startsWith("--")) throw new Error(`Unknown option: ${arg}`);
    else options.url = arg;
  }
  return options;
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const stats = new Map();

function record(route, ms, outcome) {
  let entry = stats.get(route);
  if (!entry) stats.set(route, (entry = { times: [], ok: 0, rejected: 0, errors: 0, statuses: {} }));
  entry.times.push(ms);
  entry.statuses[outcome] = (entry.statuses[outcome] ?? 0) + 1;
  if (outcome === "429") entry.rejected += 1;
  else if (/^[23]/.test(outcome) || outcome === "409") entry.ok += 1;
  else entry.errors += 1;
}

/** One request, timed and recorded under `route`. Never throws. */
async function request(base, route, method, path, { token, body } = {}) {
  const started = performance.now();
  try {
    const response = await fetch(base + path, {
      method,
      headers: {
        ...(body === undefined ? {} : { "Content-Type": "application/json" }),
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS),
    });
    const text = await response.text();
    let json = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      // not JSON
    }
    record(route, performance.now() - started, String(response.status));
    return { status: response.status, json };
  } catch (error) {
    const timedOut = error?.name === "TimeoutError" || error?.name === "AbortError";
    record(route, performance.now() - started, timedOut ? "timeout" : `network:${error?.cause?.code ?? "error"}`);
    return { status: 0, json: null };
  }
}

async function runPlayer(base, account, endAt, thinkMs) {
  while (performance.now() < endAt) {
    const roll = Math.random();
    if (roll < 0.15) {
      const reply = await request(base, "POST /api/auth/login", "POST", "/api/auth/login", {
        body: { username: account.username, password: account.password },
      });
      if (reply.status === 200 && reply.json?.token) account.token = reply.json.token;
    } else if (roll < 0.35) {
      await request(base, "GET /api/health", "GET", "/api/health");
    } else if (roll < 0.65) {
      await request(base, "GET /api/pvp/leaderboard", "GET", "/api/pvp/leaderboard", { token: account.token });
    } else if (roll < 0.8) {
      await request(base, "GET /api/save", "GET", "/api/save", { token: account.token });
    } else {
      const reply = await request(base, "PUT /api/save", "PUT", "/api/save", {
        token: account.token,
        body: { save: { ...validSave(), money: Math.floor(Math.random() * 1000) }, revision: account.revision },
      });
      if (reply.status === 200 || reply.status === 409) account.revision = reply.json?.revision ?? account.revision;
    }
    if (thinkMs > 0) await sleep(thinkMs * (0.5 + Math.random()));
  }
}

function printReport(elapsedSeconds) {
  const rows = [...stats.entries()].sort(([a], [b]) => a.localeCompare(b));
  const pad = (value, width) => String(value).padStart(width);
  console.log(`\n${"route".padEnd(26)}${pad("count", 7)}${pad("errors", 8)}${pad("429", 6)}${pad("p50", 8)}${pad("p95", 8)}${pad("p99", 8)}${pad("max", 8)}  statuses`);
  let total = 0;
  let errors = 0;
  for (const [route, entry] of rows) {
    total += entry.times.length;
    errors += entry.errors;
    const round = (value) => Math.round(value);
    console.log(
      `${route.padEnd(26)}${pad(entry.times.length, 7)}${pad(entry.errors, 8)}${pad(entry.rejected, 6)}` +
        `${pad(round(percentile(entry.times, 50)), 8)}${pad(round(percentile(entry.times, 95)), 8)}` +
        `${pad(round(percentile(entry.times, 99)), 8)}${pad(round(Math.max(...entry.times)), 8)}  ${JSON.stringify(entry.statuses)}`,
    );
  }
  console.log(`\n${total} requests in ${elapsedSeconds.toFixed(1)} s (${(total / elapsedSeconds).toFixed(1)} per second), ${errors} errors. Times are in milliseconds.`);
  return errors;
}

async function main() {
  const options = parseOptions(process.argv.slice(2));
  const base = localBaseUrl(options.url);
  console.log(`Load test against ${base}: ${options.users} players, ${options.seconds} s, think time ${options.thinkMs} ms`);
  const run = randomBytes(4).toString("hex");
  const accounts = [];
  let errors = 0;
  const setupDeadline = performance.now() + SETUP_TIMEOUT_MS;

  try {
    const live = await request(base, "setup GET /api/live", "GET", "/api/live");
    if (live.status !== 200) throw new Error(`GET /api/live answered ${live.status}. Is the server running?`);
    for (let i = 0; i < options.users; i += 1) {
      if (performance.now() > setupDeadline) throw new Error("Creating the accounts took too long.");
      const account = { username: `load_${run}_${i}`, password: `slate river ${randomBytes(3).toString("hex")} anchor` };
      const reply = await request(base, "setup POST /api/auth/register", "POST", "/api/auth/register", {
        body: { username: account.username, password: account.password, accepted: true },
      });
      if (reply.status === 429) throw new Error("429 while creating accounts: start the server with AUTH_LIMIT_PER_MINUTE=100000 for this test.");
      if (reply.status !== 200 || !reply.json?.token) throw new Error(`register answered ${reply.status}`);
      account.token = reply.json.token;
      accounts.push(account);
      const saved = await request(base, "setup PUT /api/save", "PUT", "/api/save", { token: account.token, body: { save: validSave(), revision: 0 } });
      account.revision = saved.json?.revision ?? 1;
    }
    // the setup requests are shown, but kept apart from the traffic below
    const setup = new Map(stats);
    stats.clear();

    const started = performance.now();
    const endAt = started + options.seconds * 1000;
    await Promise.all(accounts.map((account) => runPlayer(base, account, endAt, options.thinkMs)));
    const elapsed = (performance.now() - started) / 1000;
    errors = printReport(elapsed);

    console.log("\nSetup (not part of the figures above):");
    for (const [route, entry] of setup) {
      console.log(`  ${route}: ${entry.times.length} requests, p50 ${Math.round(percentile(entry.times, 50))} ms, max ${Math.round(Math.max(...entry.times))} ms, ${JSON.stringify(entry.statuses)}`);
    }
  } finally {
    // clean up: delete the throw-away accounts, a failure here is only reported
    let left = 0;
    for (const account of accounts) {
      const login = await request(base, "cleanup login", "POST", "/api/auth/login", { body: { username: account.username, password: account.password } });
      const gone = login.json?.token
        ? await request(base, "cleanup delete", "DELETE", "/api/account", { token: login.json.token, body: { password: account.password } })
        : login;
      if (gone.status !== 204) left += 1;
    }
    if (left > 0) console.log(`Could not delete ${left} of ${accounts.length} load accounts (names start with load_${run}_).`);
    else if (accounts.length > 0) console.log(`Deleted ${accounts.length} load accounts.`);
  }
  if (errors > 0) process.exitCode = 1;
}

const isMain = process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;
if (isMain) {
  const hardStop = setTimeout(() => {
    console.error("Load test stopped: hard time limit reached.");
    process.exit(2);
  }, 30 * 60_000);
  hardStop.unref();
  main().catch((error) => {
    console.error(error.message);
    process.exitCode = 1;
  });
}
