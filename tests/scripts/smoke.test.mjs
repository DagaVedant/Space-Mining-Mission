// Tests of the API wait in smoke.mjs with a fake fetch and clock. Run: node --test tests/scripts/smoke.test.mjs
import assert from "node:assert/strict";
import { test } from "node:test";
import { waitForApi } from "../../scripts/smoke.mjs";

const URL = "https://api.example.invalid/api/live";

const reply = (status, body = { ok: true }) => ({ status, ok: status >= 200 && status < 300, json: async () => body });
const refused = () => Object.assign(new TypeError("fetch failed"), { cause: { code: "ECONNREFUSED" } });

/** A fake fetch that answers from a list (a number is a status, an Error is thrown) and a clock that sleep advances. */
function fake(answers) {
  const state = { calls: 0, time: 0 };
  return {
    state,
    options: {
      fetchImpl: async () => {
        const answer = answers[Math.min(state.calls++, answers.length - 1)];
        if (answer instanceof Error) throw answer;
        return typeof answer === "number" ? reply(answer) : answer;
      },
      sleepImpl: async (ms) => {
        state.time += ms;
      },
      now: () => state.time,
      log: () => {},
    },
  };
}

test("502, 503, 504 and connection errors mean starting: it keeps polling until the server answers", async () => {
  const { state, options } = fake([502, refused(), 503, 504, new DOMException("timed out", "TimeoutError"), 200]);
  assert.equal(await waitForApi(URL, options), 6);
  assert.equal(state.calls, 6);
});

test("a server that is ready at once is one request", async () => {
  const { state, options } = fake([200]);
  assert.equal(await waitForApi(URL, options), 1);
  assert.equal(state.calls, 1);
});

test("a restart of 130 seconds is waited out", async () => {
  const answers = Array(26).fill(502).concat([200]);
  const { state, options } = fake(answers);
  await waitForApi(URL, options);
  assert.equal(state.time, 26 * 5_000);
});

test("a 404 fails at once", async () => {
  const { state, options } = fake([404, 200]);
  await assert.rejects(waitForApi(URL, options), /HTTP 404/);
  assert.equal(state.calls, 1);
});

test("a 200 with the wrong body fails at once", async () => {
  for (const body of [{ ok: false }, { status: "up" }, null]) {
    const { state, options } = fake([reply(200, body), 200]);
    await assert.rejects(waitForApi(URL, options), /unexpected answer/);
    assert.equal(state.calls, 1);
  }
  const { state, options } = fake([{ status: 200, ok: true, json: async () => Promise.reject(new SyntaxError("bad")) }, 200]);
  await assert.rejects(waitForApi(URL, options), /not JSON/);
  assert.equal(state.calls, 1);
});

test("a server that never starts fails after the deadline of 5 minutes", async () => {
  const { state, options } = fake([502]);
  await assert.rejects(waitForApi(URL, options), /no answer within 300 s, last: HTTP 502/);
  assert.ok(state.time >= 290_000 && state.time <= 300_000, `waited ${state.time} ms`);
});

test("a server that is down for good reports the connection error", async () => {
  const { options } = fake([refused()]);
  await assert.rejects(waitForApi(URL, options), /no answer within 300 s, last: no answer \(ECONNREFUSED\)/);
});
