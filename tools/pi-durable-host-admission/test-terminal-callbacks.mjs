import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { mkdir, mkdtemp, readFile, rm } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath, URL } from "node:url";

async function until(predicate) {
  for (let i = 0; i < 500; i++) {
    if (predicate()) return;
    await delay(25);
  }
  assert.fail("callback did not arrive");
}

async function setup(t, budget, failures, failEvents = false) {
  const dir = await mkdtemp(join(tmpdir(), "weaver-terminal-"));
  const runtimeId = randomUUID(), runId = randomUUID();
  const seen = { failures, terminalEvents: [], events: [], results: [], requests: 0, logs: "" };
  const service = createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const text = Buffer.concat(chunks).toString();
    if (req.url === "/v1/chat/completions") {
      seen.requests++;
      res.writeHead(200, { "content-type": "text/event-stream" });
      for (const [delta, finish_reason] of [[{ role: "assistant", content: "original" }, null], [{}, "stop"]]) {
        const frame = { id: "fixture", object: "chat.completion.chunk", model: "loopback-1", created: 1,
          choices: [{ index: 0, delta, finish_reason }] };
        res.write("data: " + JSON.stringify(frame) + "\n\n");
      }
      return res.end("data: [DONE]\n\n");
    }
    if (req.url.endsWith("/events")) {
      const events = JSON.parse(text).events.map(e => e.type);
      if (events.includes("run.completed") && failEvents) {
        seen.terminalEvents.push(text);
        if (seen.terminalEvents.length <= 5) return res.writeHead(503).end();
      }
      seen.events.push(...events);
    } else if (req.url.endsWith("/result")) {
      seen.results.push(text);
      if (seen.results.length <= seen.failures) return res.writeHead(503).end();
    }
    res.writeHead(204).end();
  });
  service.listen(0, "127.0.0.1");
  await once(service, "listening");
  const origin = "http://127.0.0.1:" + service.address().port;
  const children = [];
  t.after(async () => {
    for (const { child, exit } of children) {
      if (child.exitCode === null) child.kill("SIGKILL");
      await exit;
    }
    service.close();
    service.closeAllConnections();
    await rm(dir, { recursive: true, force: true });
  });
  async function start() {
    const child = spawn(process.execPath, [fileURLToPath(new URL("src/host.mjs", import.meta.url))], {
      env: { PORT: "0", WEAVER_RUNTIME_ID: runtimeId, WEAVER_DATA_DIR: dir, WEAVER_PLATFORM_TOKEN: "fixture",
        WEAVER_HOST_DRAIN_MS: String(budget), WEAVER_MODEL_MODE: "loopback", WEAVER_LOOPBACK_BASE_URL: origin + "/v1" },
      stdio: ["ignore", "pipe", "pipe"],
    });
    const exit = once(child, "exit");
    children.push({ child, exit });
    child.stderr.on("data", data => { seen.logs += data; });
    const [first] = await Promise.race([once(child.stdout, "data"), exit]);
    const url = "http://127.0.0.1:" + JSON.parse(String(first)).listening + "/runtime/v1/runs";
    return { url, stop: () => { child.kill("SIGTERM"); return exit; } };
  }
  const host = await start();
  const digest = "sha256:" + "a".repeat(64);
  const response = await globalThis.fetch(host.url, {
    method: "POST", headers: { authorization: "Bearer fixture", "content-type": "application/json" },
    body: JSON.stringify({ runId, runtimeId, agentVersionId: randomUUID(), deploymentRevisionId: randomUUID(),
      input: { message: "hello" }, artifact: { digest, uri: "weaver-agent-data:" + digest, manifest: {} },
      callbackBaseUrl: origin }),
  });
  assert.equal(response.status, 202);
  const metadata = async () => JSON.parse(await readFile(join(dir, "runs", runId + ".json"), "utf8"));
  return { seen, host, start, metadata, dir };
}

test("after exhausted retries drain delivers the exact successful result without replay", { timeout: 25000 }, async t => {
  const { seen, host, metadata } = await setup(t, 10000, 8);
  await until(() => seen.logs.includes("CALLBACK_UNCONFIRMED"));
  assert.equal((await metadata()).resultSent, false);
  assert.deepEqual(await host.stop(), [0, null]);
  assert.equal(seen.results.length, 9);
  assert.equal(new Set(seen.results).size, 1);
  assert.equal(JSON.parse(seen.results[0]).outcome, "succeeded");
  assert.deepEqual(seen.events, ["run.started", "run.completed"]);
  assert.equal(seen.requests, 1);
  assert.equal((await metadata()).resultSent, true);
});

test("drain times out nonzero and a same-directory restart only redelivers callbacks", { timeout: 25000 }, async t => {
  const { seen, host, start, metadata, dir } = await setup(t, 2000, Infinity);
  await until(() => seen.logs.includes("CALLBACK_UNCONFIRMED"));
  assert.deepEqual(await host.stop(), [1, null]);
  assert.match(seen.logs, /"code":"DRAIN_TIMEOUT","inFlight":0,"unconfirmed":1/);
  const record = await metadata();
  assert.equal(record.pendingDelivery.flushed, 2);
  assert.equal(JSON.stringify(record.pendingDelivery.result), seen.results[0]);
  const attempts = seen.results.length;
  seen.failures = 0;
  const unreadable = join(dir, "runs", "unreadable.json");
  await mkdir(unreadable);
  const restarting = start();
  await until(() => seen.logs.includes("run-recovery-unavailable"));
  assert.equal(seen.results.length, attempts);
  await rm(unreadable, { recursive: true });
  const next = await restarting;
  await until(() => seen.results.length > attempts);
  assert.deepEqual(await next.stop(), [0, null]);
  assert.equal(new Set(seen.results).size, 1);
  assert.deepEqual(seen.events, ["run.started", "run.completed"]);
  assert.equal(seen.requests, 1);
  assert.equal((await metadata()).resultSent, true);
});

test("pending completion events must be acknowledged before the result", { timeout: 25000 }, async t => {
  const { seen, host } = await setup(t, 10000, 0, true);
  await until(() => seen.logs.includes("CALLBACK_UNCONFIRMED"));
  assert.equal(seen.results.length, 0);
  assert.deepEqual(await host.stop(), [0, null]);
  assert.equal(seen.terminalEvents.length, 6);
  assert.equal(new Set(seen.terminalEvents).size, 1);
  assert.deepEqual(seen.events, ["run.started", "run.completed"]);
  assert.equal(seen.results.length, 1);
  assert.equal(JSON.parse(seen.results[0]).output, "original");
  assert.equal(seen.requests, 1);
});
