#!/usr/bin/env node
// End-to-end test of the real server over HTTP and WebSocket: register, cloud save, a ranked match between two
// players, password recovery and account deletion. Node built-ins only (fetch, WebSocket); Node 22 or newer.
//
//   node scripts/e2e.mjs [http://127.0.0.1:3001]        (or set E2E_BASE_URL)
//
// It creates throw-away accounts and deletes them again. It REFUSES any base URL that is not this machine
// (localhost, 127.x.x.x or ::1): it registers accounts and sends passwords, which must never go to a live service.
// Start the server for it with BREACH_CHECK=off (no outside network call) and AUTH_LIMIT_PER_MINUTE=200
// (this test makes about 20 sign-in style requests from one address; the default is 12 a minute).
import { randomBytes } from "node:crypto";
import process from "node:process";
import { pathToFileURL } from "node:url";

const TIMEOUT_MS = 15_000;
const DEADLINE_MS = 120_000;

/** Returns the URL without a trailing slash, or throws when it is not a local address. */
export function localBaseUrl(value) {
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

/** A WebSocket with a message log and a wait helper. */
function openSocket(base, name) {
  const url = base.replace(/^http/, "ws") + "/ws";
  const ws = new WebSocket(url);
  const messages = [];
  let closed = null;
  ws.addEventListener("message", (event) => {
    try {
      messages.push(JSON.parse(String(event.data)));
    } catch {
      messages.push({ type: "unparsed" });
    }
  });
  ws.addEventListener("close", (event) => {
    closed = { code: event.code };
  });
  const opened = new Promise((resolve, reject) => {
    ws.addEventListener("open", () => resolve(), { once: true });
    ws.addEventListener("error", () => reject(new Fatal(`${name}: WebSocket could not connect to ${url}`)), { once: true });
  });
  return {
    name,
    messages,
    opened,
    send: (message) => ws.send(JSON.stringify(message)),
    close: () => ws.close(1000, "e2e"),
    closed: () => closed,
    async waitFor(predicate, ms = 15_000) {
      const end = Date.now() + ms;
      while (Date.now() < end) {
        const found = messages.find(predicate);
        if (found) return found;
        if (closed) return null;
        await sleep(50);
      }
      return null;
    },
  };
}

export function validSave() {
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

async function main() {
  const base = localBaseUrl(process.argv[2] ?? process.env.E2E_BASE_URL ?? "http://127.0.0.1:3001");
  if (typeof WebSocket === "undefined") throw new Fatal("This test needs a global WebSocket (Node 22 or newer).");
  console.log(`End-to-end test against ${base}`);
  const { call } = makeClient(base);
  const run = random(4);
  const alice = { username: `e2e_a_${run}`, password: `violet harbor ${random(3)} lantern` };
  const bob = { username: `e2e_b_${run}`, password: `copper meadow ${random(3)} orbit` };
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

    // a second player, then a ranked match over the WebSocket
    reply = await call("POST", "/api/auth/register", { body: { username: bob.username, password: bob.password, accepted: true } });
    must(reply.status === 200, `second register answered ${reply.status}`);
    bob.token = reply.json.token;
    created.push(bob);

    const a = openSocket(base, "alice");
    const b = openSocket(base, "bob");
    try {
      await Promise.all([a.opened, b.opened]);
      a.send({ type: "authenticate", token: alice.token });
      b.send({ type: "authenticate", token: bob.token });
      const authA = await a.waitFor((m) => m.type === "authenticated");
      const authB = await b.waitFor((m) => m.type === "authenticated");
      check("both sockets authenticate with their session tokens", authA?.username === alice.username && authB?.username === bob.username, JSON.stringify([authA, authB]));
      a.send({ type: "queue", ranked: true });
      b.send({ type: "queue", ranked: true });
      const foundA = await a.waitFor((m) => m.type === "match-found");
      const foundB = await b.waitFor((m) => m.type === "match-found");
      check(
        "ranked match starts for both players",
        foundA?.ranked === true && foundB?.ranked === true && foundA.opponent === bob.username && foundB.opponent === alice.username,
        JSON.stringify([foundA, foundB]),
      );
      must(foundA && foundB, "no ranked match was found");
      for (let i = 0; i < 20; i++) {
        a.send({ type: "input", ax: 0, ay: 0, aim: 0, fire: true, boost: false });
        b.send({ type: "input", ax: 0, ay: 0, aim: Math.PI, fire: false, boost: false });
        await sleep(50);
      }
      const snapshot = await a.waitFor((m) => m.type === "snapshot" && m.projectiles?.length > 0, 5_000);
      check("snapshots arrive and show the shots that were fired", !!snapshot && snapshot.players?.length === 2, JSON.stringify(snapshot)?.slice(0, 120));
      // bob leaves: alice wins by forfeit and the result is rated
      b.close();
      const ended = await a.waitFor((m) => m.type === "match-ended", 10_000);
      check(
        "when the rival leaves the match ends as a rated win",
        ended?.winner === foundA.playerId && ended.ranked === true && ended.ratingChange > 0,
        JSON.stringify(ended),
      );
      await sleep(500);
      reply = await call("GET", "/api/pvp/stats", { token: alice.token });
      check("winner's record shows 1 win and a higher season rating", reply.json?.wins === 1 && reply.json?.seasonRating > 1000, JSON.stringify(reply.json));
      reply = await call("GET", "/api/pvp/leaderboard", { token: alice.token });
      // the board shows the top 20: on a database with other players alice may legitimately not be on it
      const board = reply.json?.players;
      const sorted = Array.isArray(board) && board.every((p, i) => typeof p.username === "string" && typeof p.rating === "number" && p.rank === i + 1 && (i === 0 || board[i - 1].rating >= p.rating));
      check("leaderboard lists the ranked players, best first", reply.status === 200 && sorted && board.length > 0 && (board.length === 20 || board.some((p) => p.username === alice.username)), JSON.stringify(reply.json)?.slice(0, 160));
    } finally {
      a.close();
      b.close();
    }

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

const isMain = process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;
if (isMain) {
  const timer = setTimeout(() => {
    console.error(`FAIL e2e took longer than ${DEADLINE_MS / 1000} seconds`);
    process.exit(2);
  }, DEADLINE_MS);
  main()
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
