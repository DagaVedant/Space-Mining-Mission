#!/usr/bin/env node
// Read-only check that the published game answers: GET the site and GET /api/live. Node built-ins only.
//
//   SITE_URL        the game page, for example https://owner.github.io/repo/ (optional)
//   API_LIVE_URL    the full URL of /api/live (optional)
//   API_BASE_URL    the API root; /api/live is added when API_LIVE_URL is not set (optional)
//
// A URL that is not set is skipped and the output says so. When there is nothing to check at all, it prints a
// GitHub warning annotation and exits 0 (an unset optional setting is not a failure, but it is never silent).
// A URL that is set and does not answer fails with exit code 1.
import process from "node:process";
import { pathToFileURL } from "node:url";

// The free API server sleeps when idle and needs about a minute to wake: wait for it instead of failing at once.
const API_TIMEOUT_MS = 90_000;
const SITE_TIMEOUT_MS = 20_000;
const ATTEMPTS = 3;
const PAUSE_MS = 5_000;

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function asUrl(value, name) {
  try {
    const url = new URL(value);
    if (url.protocol !== "https:" && url.protocol !== "http:") throw new Error("not http(s)");
    return url;
  } catch {
    throw new Error(`${name} must be an absolute http(s) URL, got: ${value}`);
  }
}

/** The URLs to check, from the environment. Pure, so it can be tested. */
export function targets(env) {
  const site = (env.SITE_URL ?? "").trim();
  const live = (env.API_LIVE_URL ?? "").trim();
  const base = (env.API_BASE_URL ?? "").trim().replace(/\/+$/, "");
  return {
    site: site ? asUrl(site, "SITE_URL") : null,
    api: live ? asUrl(live, "API_LIVE_URL") : base ? asUrl(`${base}/api/live`, "API_BASE_URL") : null,
  };
}

async function fetchOnce(url, timeoutMs) {
  const response = await fetch(url, {
    redirect: "follow",
    signal: AbortSignal.timeout(timeoutMs),
    headers: { "user-agent": "asteroid-breaker-smoke/1.0", accept: "application/json,text/html;q=0.9,*/*;q=0.8" },
  });
  if (!response.ok) throw new Error(`answered HTTP ${response.status}`);
  return response;
}

async function withRetries(label, task) {
  let last;
  for (let attempt = 1; attempt <= ATTEMPTS; attempt++) {
    try {
      return await task();
    } catch (error) {
      last = error;
      console.log(`${label}: attempt ${attempt} of ${ATTEMPTS} failed: ${error.message}`);
      if (attempt < ATTEMPTS) await sleep(PAUSE_MS);
    }
  }
  throw new Error(`${label} is not healthy: ${last.message}`);
}

async function checkSite(url) {
  await withRetries(`site ${url}`, async () => {
    const response = await fetchOnce(url, SITE_TIMEOUT_MS);
    const type = (response.headers.get("content-type") ?? "").toLowerCase();
    if (!type.includes("text/html")) throw new Error(`content type is not HTML: ${type || "unknown"}`);
    const body = await response.text();
    if (!/<html[\s>]/i.test(body)) throw new Error("the response does not look like an HTML page");
  });
  console.log(`site ok: ${url}`);
}

async function checkApi(url) {
  await withRetries(`API ${url}`, async () => {
    const response = await fetchOnce(url, API_TIMEOUT_MS);
    let body;
    try {
      body = await response.json();
    } catch {
      throw new Error("the response is not JSON");
    }
    if (body?.ok !== true) throw new Error(`unexpected answer: ${JSON.stringify(body).slice(0, 100)}`);
  });
  console.log(`API ok: ${url}`);
}

async function main() {
  const { site, api } = targets(process.env);
  if (!site && !api) {
    const message =
      "Nothing to check: set SITE_URL and API_LIVE_URL (or API_BASE_URL, which the VITE_API_URL repository variable provides).";
    console.log(`NOTHING CHECKED. ${message}`);
    if (process.env.GITHUB_ACTIONS) console.log(`::warning title=Smoke test checked nothing::${message}`);
    return;
  }
  if (!site) {
    const message = "SITE_URL is not set: the site was not checked.";
    console.log(`SKIPPED. ${message}`);
    if (process.env.GITHUB_ACTIONS) console.log(`::warning title=Site not checked::${message}`);
  }
  if (!api) {
    const message = "API_LIVE_URL and API_BASE_URL are not set: the API was not checked.";
    console.log(`SKIPPED. ${message}`);
    if (process.env.GITHUB_ACTIONS) console.log(`::warning title=API not checked::${message}`);
  }
  const problems = [];
  for (const [url, check] of [[site, checkSite], [api, checkApi]]) {
    if (!url) continue;
    try {
      await check(url.toString());
    } catch (error) {
      problems.push(error.message);
      console.error(`FAIL ${error.message}`);
    }
  }
  if (problems.length > 0) process.exitCode = 1;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch((error) => {
    console.error(`FAIL ${error.message}`);
    process.exitCode = 1;
  });
}
