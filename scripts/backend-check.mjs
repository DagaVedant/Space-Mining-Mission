#!/usr/bin/env node
// End-to-end and load checks of the real server over HTTP.
//
//   node scripts/backend-check.mjs [http://127.0.0.1:3001] [--load] [--users 10] [--seconds 30] [--think-ms 500]
//
// Default: end-to-end account, save, recovery and deletion checks. Use --load to simulate players instead.
// Both modes create throw-away accounts, delete them again and REFUSE any base URL that is not this machine
// (localhost, 127.x.x.x or ::1). Start the server with BREACH_CHECK=off. The end-to-end test needs
// AUTH_LIMIT_PER_MINUTE=200; load mode needs AUTH_LIMIT_PER_MINUTE, HEALTH_LIMIT_PER_MINUTE and
// SAVE_LIMIT_PER_MINUTE set high enough for the chosen request rate.
import { randomBytes } from "node:crypto";
import process from "node:process";
import { pathToFileURL } from "node:url";

const TIMEOUT_MS = 15_000;
const DEADLINE_MS = 120_000;
const LOAD_REQUEST_TIMEOUT_MS = 20_000;
const LOAD_SETUP_TIMEOUT_MS = 120_000;

/** Returns the URL without a trailing slash, or throws when it is not a local address. */
function localBaseUrl(value) {
  let url;
  try {
    url = new URL(value);
  } catch {
    throw new Error(`Base URL is not a valid URL: ${value}`);
  }
  if (url.protocol !== "http:" && url.protocol !== "https:") {
    throw new Error(`Base URL must be http or https: ${value}`);
  }
  if (url.username || url.password) throw new Error("Base URL must not contain credentials.");
  const host = url.hostname.toLowerCase();
  const local = host === "localhost" || host === "[::1]" || host === "::1" || /^127(\.\d{1,3}){3}$/.test(host);
  if (!local) {
    throw new Error(`Refusing to run against ${url.host}: this test creates accounts and only runs against localhost.`);
  }
  return `${url.protocol}//${url.host}`;
}

const failures = [];
function check(name, ok, detail = "") {
  console.log(`${ok ? "PASS" : "FAIL"} ${name}${!ok && detail ? ` :: ${detail}` : ""}`);
  if (!ok) failures.push(name);
}

class Fatal extends Error {}

function must(condition, message) {
  if (!condition) throw new Fatal(message);
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const random = (n) => randomBytes(n).toString("hex");

function makeClient(base) {
  async function call(method, path, { token, body } = {}) {
    const response = await fetch(base + path, {
      method,
      headers: {
        ...(body === undefined ? {} : { "Content-Type": "application/json" }),
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(TIMEOUT_MS),
    }).catch((error) => {
      throw new Fatal(`${method} ${base}${path} failed: ${error?.cause?.code ?? error?.message ?? error}`);
    });
    const text = await response.text();
    let json = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      // not JSON: left as null
    }
    if (response.status === 429) {
      throw new Fatal(`${method} ${path} answered 429: start the server with AUTH_LIMIT_PER_MINUTE=200 for this test.`);
    }
    return { status: response.status, json };
  }
  return { call };
}

function validSave() {
  return {
    v: 5,
    money: 120,
    lifetime: 120,
    sector: 0,
    sectorEarned: 0,
    levels: {},
    won: false,
    discoveries: [],
    company: {},
    run: null,
  };
}

async function runE2E() {
  const base = localBaseUrl(process.argv[2] ?? process.env.E2E_BASE_URL ?? "http://127.0.0.1:3001");
  console.log(`End-to-end test against ${base}`);
  const { call } = makeClient(base);
  const run = random(4);
  const alice = { username: `e2e_a_${run}`, password: `violet harbor ${random(3)} lantern` };
  const created = [];

  try {
    // server up
    const live = await call("GET", "/api/live");
    must(live.status === 200 && live.json?.ok === true, `GET /api/live did not answer 200 {"ok":true} (status ${live.status}). Is the server running?`);
    const health = await call("GET", "/api/health");
    check("health: GET /api/health 200 (database reachable)", health.status === 200 && health.json?.ok === true, `status ${health.status}`);

    // register
    let reply = await call("POST", "/api/auth/register", { body: { username: alice.username, password: alice.password } });
    check("register without the terms flag is refused (400 terms_required)", reply.status === 400 && reply.json?.code === "terms_required", JSON.stringify(reply));
    reply = await call("POST", "/api/auth/register", { body: { username: alice.username, password: "short", accepted: true } });
    check("register with a short password is refused (400 weak_password)", reply.status === 400 && reply.json?.code === "weak_password", JSON.stringify(reply));
    reply = await call("POST", "/api/auth/register", { body: { username: alice.username, password: "qwertyuiop1234567890", accepted: true } });
    check("register with a common password is refused (400 weak_password)", reply.status === 400 && reply.json?.code === "weak_password", JSON.stringify(reply));
    reply = await call("POST", "/api/auth/register", { body: { username: alice.username, password: alice.password, accepted: true } });
    must(reply.status === 200, `register answered ${reply.status}: ${JSON.stringify(reply.json)}`);
    check(
      "register: 200 with token, user and a recovery code",
      typeof reply.json.token === "string" && reply.json.user?.username === alice.username && typeof reply.json.recoveryCode === "string",
      JSON.stringify(Object.keys(reply.json)),
    );
    alice.token = reply.json.token;
    alice.recoveryCode = reply.json.recoveryCode;
    created.push(alice);
    reply = await call("POST", "/api/auth/register", { body: { username: alice.username, password: alice.password, accepted: true } });
    check("register: a taken username answers 409", reply.status === 409, `status ${reply.status}`);

    check("private route without a token answers 401", (await call("GET", "/api/me")).status === 401);
    reply = await call("GET", "/api/me", { token: alice.token });
    check("GET /api/me with the token answers the username", reply.status === 200 && reply.json?.user?.username === alice.username, JSON.stringify(reply.json));

    // cloud save
    check("no cloud save yet: 404", (await call("GET", "/api/save", { token: alice.token })).status === 404);
    reply = await call("PUT", "/api/save", { token: alice.token, body: { save: validSave(), revision: 0 } });
    check("first save: PUT /api/save 200 with revision 1", reply.status === 200 && reply.json?.revision === 1, JSON.stringify(reply));
    reply = await call("GET", "/api/save", { token: alice.token });
    check("save comes back as written", reply.status === 200 && reply.json?.save?.money === 120 && reply.json?.revision === 1, JSON.stringify(reply.json)?.slice(0, 120));
    reply = await call("PUT", "/api/save", { token: alice.token, body: { save: validSave(), revision: 0 } });
    check("saving over a stale revision answers 409 with the current revision", reply.status === 409 && reply.json?.revision === 1, JSON.stringify(reply));
    reply = await call("PUT", "/api/save", { token: alice.token, body: { save: { ...validSave(), money: 130 }, revision: 1 } });
    check("saving with the current revision answers 200 and revision 2", reply.status === 200 && reply.json?.revision === 2, JSON.stringify(reply));
    reply = await call("PUT", "/api/save", { token: alice.token, body: { save: { v: 5 }, revision: 2 } });
    check("an invalid save is refused (400)", reply.status === 400, `status ${reply.status}`);

    // password recovery with the one-time code
    const newPassword = `granite willow ${random(3)} comet`;
    reply = await call("POST", "/api/auth/recover", { body: { username: alice.username, recoveryCode: "AAAAA-AAAAA-AAAAA-AAAAA", newPassword } });
    check("recovery with a wrong code answers 401 invalid_recovery", reply.status === 401 && reply.json?.code === "invalid_recovery", JSON.stringify(reply));
    reply = await call("POST", "/api/auth/recover", { body: { username: alice.username, recoveryCode: alice.recoveryCode, newPassword } });
    check("recovery with the code: 200, new session and a new code", reply.status === 200 && typeof reply.json?.token === "string" && typeof reply.json?.recoveryCode === "string" && reply.json.recoveryCode !== alice.recoveryCode, JSON.stringify(reply.json && Object.keys(reply.json)));
    const oldToken = alice.token;
    const usedCode = alice.recoveryCode;
    alice.token = reply.json?.token;
    alice.recoveryCode = reply.json?.recoveryCode;
    check("recovery signs the old session out", (await call("GET", "/api/me", { token: oldToken })).status === 401);
    check("the recovery code works only once", (await call("POST", "/api/auth/recover", { body: { username: alice.username, recoveryCode: usedCode, newPassword: `${newPassword} again` } })).status === 401);
    reply = await call("POST", "/api/auth/login", { body: { username: alice.username, password: alice.password } });
    check("the old password no longer signs in", reply.status === 401);
    alice.password = newPassword;
    reply = await call("POST", "/api/auth/login", { body: { username: alice.username, password: alice.password } });
    check("the new password signs in", reply.status === 200 && typeof reply.json?.token === "string", JSON.stringify(reply));
    alice.token = reply.json?.token ?? alice.token;
    reply = await call("GET", "/api/save", { token: alice.token });
    check("the cloud save survived the recovery", reply.status === 200 && reply.json?.save?.money === 130, JSON.stringify(reply.json)?.slice(0, 100));
  } finally {
    // delete every account this run made, so a second run starts from the same state
    for (const account of created) {
      try {
        const login = await call("POST", "/api/auth/login", { body: { username: account.username, password: account.password } });
        if (login.status !== 200) continue;
        const wrong = await call("DELETE", "/api/account", { token: login.json.token, body: { password: `${account.password} wrong` } });
        if (account === created[0]) check("delete with a wrong password is refused (403)", wrong.status === 403 && wrong.json?.code === "wrong_password", `status ${wrong.status}`);
        const gone = await call("DELETE", "/api/account", { token: login.json.token, body: { password: account.password } });
        check(`delete account ${account.username}: 204`, gone.status === 204, `status ${gone.status}`);
        const again = await call("POST", "/api/auth/login", { body: { username: account.username, password: account.password } });
        check(`deleted account ${account.username} can no longer sign in`, again.status === 401, `status ${again.status}`);
        const stale = await call("GET", "/api/me", { token: login.json.token });
        check(`deleted account ${account.username}: its session is gone`, stale.status === 401, `status ${stale.status}`);
      } catch (error) {
        check(`cleanup of ${account.username}`, false, String(error?.message ?? error));
      }
    }
  }
}

function parseLoadOptions(argv) {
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

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const stats = new Map();

function record(route, ms, outcome) {
  let entry = stats.get(route);
  if (!entry) stats.set(route, (entry = { times: [], rejected: 0, errors: 0, statuses: {} }));
  entry.times.push(ms);
  entry.statuses[outcome] = (entry.statuses[outcome] ?? 0) + 1;
  if (outcome === "429") entry.rejected += 1;
  else if (!/^[23]/.test(outcome) && outcome !== "409") entry.errors += 1;
}

async function loadRequest(base, route, method, path, { token, body } = {}) {
  const started = performance.now();
  try {
    const response = await fetch(base + path, {
      method,
      headers: {
        ...(body === undefined ? {} : { "Content-Type": "application/json" }),
        ...(token ? { Authorization: `Bearer ${token}` } : {}),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(LOAD_REQUEST_TIMEOUT_MS),
    });
    const text = await response.text();
    let json = null;
    try {
      json = text ? JSON.parse(text) : null;
    } catch {
      // Non-JSON responses are recorded by status.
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
      const reply = await loadRequest(base, "POST /api/auth/login", "POST", "/api/auth/login", {
        body: { username: account.username, password: account.password },
      });
      if (reply.status === 200 && reply.json?.token) account.token = reply.json.token;
    } else if (roll < 0.35) {
      await loadRequest(base, "GET /api/health", "GET", "/api/health");
    } else if (roll < 0.65) {
      await loadRequest(base, "GET /api/save", "GET", "/api/save", { token: account.token });
    } else {
      const reply = await loadRequest(base, "PUT /api/save", "PUT", "/api/save", {
        token: account.token,
        body: { save: { ...validSave(), money: Math.floor(Math.random() * 1000) }, revision: account.revision },
      });
      if (reply.status === 200 || reply.status === 409) account.revision = reply.json?.revision ?? account.revision;
    }
    if (thinkMs > 0) await delay(thinkMs * (0.5 + Math.random()));
  }
}

function percentile(values, p) {
  if (values.length === 0) return 0;
  const sorted = [...values].sort((a, b) => a - b);
  return sorted[Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1))];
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

async function runLoad(argv) {
  const options = parseLoadOptions(argv);
  const base = localBaseUrl(options.url);
  console.log(`Load test against ${base}: ${options.users} players, ${options.seconds} s, think time ${options.thinkMs} ms`);
  const run = randomBytes(4).toString("hex");
  const accounts = [];
  let errors = 0;
  const setupDeadline = performance.now() + LOAD_SETUP_TIMEOUT_MS;

  try {
    const live = await loadRequest(base, "setup GET /api/live", "GET", "/api/live");
    if (live.status !== 200) throw new Error(`GET /api/live answered ${live.status}. Is the server running?`);
    for (let i = 0; i < options.users; i += 1) {
      if (performance.now() > setupDeadline) throw new Error("Creating the accounts took too long.");
      const account = { username: `load_${run}_${i}`, password: `slate river ${randomBytes(3).toString("hex")} anchor` };
      const reply = await loadRequest(base, "setup POST /api/auth/register", "POST", "/api/auth/register", {
        body: { username: account.username, password: account.password, accepted: true },
      });
      if (reply.status === 429) throw new Error("429 while creating accounts: start the server with AUTH_LIMIT_PER_MINUTE=100000 for this test.");
      if (reply.status !== 200 || !reply.json?.token) throw new Error(`register answered ${reply.status}`);
      account.token = reply.json.token;
      accounts.push(account);
      const saved = await loadRequest(base, "setup PUT /api/save", "PUT", "/api/save", {
        token: account.token,
        body: { save: validSave(), revision: 0 },
      });
      account.revision = saved.json?.revision ?? 1;
    }
    const setup = new Map(stats);
    stats.clear();
    const started = performance.now();
    const endAt = started + options.seconds * 1000;
    await Promise.all(accounts.map((account) => runPlayer(base, account, endAt, options.thinkMs)));
    errors = printReport((performance.now() - started) / 1000);
    console.log("\nSetup (not part of the figures above):");
    for (const [route, entry] of setup) {
      console.log(`  ${route}: ${entry.times.length} requests, p50 ${Math.round(percentile(entry.times, 50))} ms, max ${Math.round(Math.max(...entry.times))} ms, ${JSON.stringify(entry.statuses)}`);
    }
  } finally {
    let left = 0;
    for (const account of accounts) {
      const login = await loadRequest(base, "cleanup login", "POST", "/api/auth/login", {
        body: { username: account.username, password: account.password },
      });
      const gone = login.json?.token
        ? await loadRequest(base, "cleanup delete", "DELETE", "/api/account", {
            token: login.json.token,
            body: { password: account.password },
          })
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
  if (process.argv.includes("--load")) {
    const timer = setTimeout(() => {
      console.error("Load test stopped: hard time limit reached.");
      process.exit(2);
    }, 30 * 60_000);
    timer.unref();
    runLoad(process.argv.slice(2).filter((arg) => arg !== "--load")).catch((error) => {
      console.error(error.message);
      process.exitCode = 1;
    });
  } else {
    const timer = setTimeout(() => {
      console.error(`FAIL e2e took longer than ${DEADLINE_MS / 1000} seconds`);
      process.exit(2);
    }, DEADLINE_MS);
    runE2E()
      .catch((error) => {
        console.error(`FAIL ${error.message}`);
        failures.push(error.message);
      })
      .finally(() => {
        clearTimeout(timer);
        console.log(failures.length === 0 ? "\nE2E OK" : `\nE2E FAILED: ${failures.length} problem(s)`);
        process.exit(failures.length === 0 ? 0 : 1);
      });
  }
}
