import test from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import { chmod, mkdir, mkdtemp, readdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { fileURLToPath, URL } from "node:url";
import { dirname, join } from "node:path";
import { createRegistry } from "@earendil-works/pi-durable";
import * as sdk from "../../packages/agent-release/lib/index.js";
import { artifactCache } from "./src/artifact-cache.mjs";
import { installCode, codeCatalog, artifactReady } from "./src/code-artifact.mjs";

const policy = { compositions: ["fixture/v1"], capabilities: [] };
async function unlock(dir) {
  await chmod(dir, 0o700);
  for (const entry of await readdir(dir, { withFileTypes: true })) {
    if (entry.isDirectory()) await unlock(join(dir, entry.name));
  }
}

async function fixture(t) {
  const tmp = await mkdtemp(join(tmpdir(), "weaver-cache-"));
  const env = {
    WEAVER_ARTIFACT_CACHE_DIR: join(tmp, "cache"), WEAVER_ARTIFACT_APPROVALS: join(tmp, "approvals"),
    WEAVER_ARTIFACT_TOKEN_FILE: join(tmp, "token"), WEAVER_RUNTIME_RELEASE_DIGEST: "sha256:" + "1".repeat(64),
    WEAVER_COMPOSITION_ID: "fixture/v1",
  };
  const requests = [];
  const files = new Map();
  const gates = new Map();
  const server = createServer(async (req, res) => {
    requests.push(req.url);
    await gates.get(req.url);
    if (req.headers.authorization === "Bearer stale") {
      await writeFile(env.WEAVER_ARTIFACT_TOKEN_FILE, "fresh");
      res.writeHead(401).end();
    } else if (req.headers.authorization !== "Bearer fresh") res.writeHead(403).end();
    else if (files.has(req.url)) res.end(files.get(req.url));
    else res.writeHead(404).end();
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(async () => {
    server.close();
    await unlock(tmp);
    await rm(tmp, { recursive: true });
  });
  env.WEAVER_ARTIFACT_BASE_URL = "http://127.0.0.1:" + server.address().port + "/";
  await writeFile(env.WEAVER_ARTIFACT_TOKEN_FILE, "fresh");
  async function build(version) {
    const source = join(tmp, version);
    const pkg = join(source, "node_modules", "shared");
    await mkdir(pkg, { recursive: true });
    await writeFile(join(source, "package.json"), JSON.stringify({
      name: "agent", version: "1.0.0", dependencies: { shared: version },
    }));
    await writeFile(join(pkg, "package.json"), JSON.stringify({ name: "shared", version, main: "index.cjs" }));
    await writeFile(join(pkg, "index.cjs"), "module.exports = " + JSON.stringify(version));
    await writeFile(join(source, "index.mjs"), `
      import version from "shared";
      export default ({defineExtension, defineTool}) => defineExtension({name:'fixture', tools:[defineTool({
        name:'probe',description:'probe',parameters:{type:'object'},
        execute:async()=>({content:[{type:'text',text:version}]})
      })]});
    `);
    const lockfile = join(source, "pnpm-lock.yaml");
    await writeFile(lockfile, "lockfileVersion: '9.0'\n");
    const { bytes, codeArtifact } = await sdk.packCodeArtifact({
      sourceRoot: source, rootPackage: source, lockfile, entrypoint: "index.mjs", compositionId: "fixture/v1",
      workspacePackages: [{ directory: source, include: ["package.json", "index.mjs"] }],
    });
    files.set("/" + codeArtifact.digest.slice(7) + ".json", bytes);
    return codeArtifact;
  }
  const a = await build("1.0.0");
  const b = await build("2.0.0");
  await writeFile(env.WEAVER_ARTIFACT_APPROVALS, [a.digest, b.digest].join("\n"));
  return { env, files, requests, a, b, gates };
}

test("concurrent requests reuse verified bytes, renew authorization and refuse corrupt replacements", async t => {
  const { env, files, requests, a, b } = await fixture(t);
  await writeFile(env.WEAVER_ARTIFACT_TOKEN_FILE, "stale");
  const cache = artifactCache(env, sdk);
  const [first, second] = await Promise.all([cache.acquire(a, policy), cache.acquire(a, policy)]);
  assert.equal(requests.length, 2);
  assert.equal(first.path, second.path);
  const file = join(first.path, "host.mjs");
  await chmod(file, 0o644);
  await writeFile(file, "invalid");
  first.release();
  first.release();
  await assert.rejects(cache.acquire(a, policy), /artifact-cache-busy/);
  second.release();
  (await cache.acquire(a, policy)).release();
  assert.equal(requests.length, 3);
  assert.equal(cache.stats().repairs, 1);
  files.set("/" + b.digest.slice(7) + ".json", Buffer.from("bad"));
  await assert.rejects(cache.acquire(b, policy), /artifact-digest-mismatch/);
  await writeFile(env.WEAVER_ARTIFACT_TOKEN_FILE, "removed");
  await assert.rejects(cache.acquire(b, policy), /artifact-authorization-failed/);
  assert.equal(cache.stats().active, 0);
});

test("a blocked download shares its result without blocking warm hits on other digests", { timeout: 5000 }, async t => {
  const { env, a, b, gates, requests } = await fixture(t);
  const cache = artifactCache(env, sdk);
  (await cache.acquire(a, policy)).release();
  const gate = Promise.withResolvers();
  gates.set("/" + b.digest.slice(7) + ".json", gate.promise);
  t.after(() => gate.resolve());
  const both = Promise.all([cache.acquire(b, policy), cache.acquire(b, policy)]);
  try {
    (await cache.acquire(a, policy)).release();
  } finally {
    gate.resolve();
  }
  for (const handle of await both) handle.release();
  assert.equal(requests.length, 2);
  assert.equal(cache.stats().active, 0);
});

test("capacity and idle expiry protect live references and allow reacquisition", async t => {
  const { env, a, b } = await fixture(t);
  const first = artifactCache(env, sdk);
  (await first.acquire(a, policy)).release();
  let now = Date.now();
  const cache = artifactCache({ ...env, WEAVER_ARTIFACT_CACHE_BYTES: first.stats().bytes + 32,
    WEAVER_ARTIFACT_IDLE_MS: 1000 }, sdk, () => now);
  const ref = await cache.acquire(a, policy);
  now += 2000;
  await assert.rejects(cache.acquire(b, policy), /artifact-cache-full/);
  ref.release();
  (await cache.acquire(b, policy)).release();
  now += 2000;
  (await cache.acquire(a, policy)).release();
  assert.equal(cache.stats().evictions, 2);
  assert.equal(cache.stats().entries, 1);
});

test("independent workers use the correct version and respect admission and tool restrictions", async t => {
  const { env, a, b, requests, gates } = await fixture(t);
  const previous = { ...process.env };
  Object.assign(process.env, env);
  t.after(() => {
    for (const k of Object.keys(env)) {
      if (Object.hasOwn(previous, k)) process.env[k] = previous[k];
      else delete process.env[k];
    }
  });
  assert.deepEqual(codeCatalog().approvedCodeArtifactDigests, [a.digest, b.digest].sort());
  assert.equal(await artifactReady(), true);
  const install = async (descriptor, allowed = ["probe"], declared = ["probe"]) => {
    const registry = createRegistry();
    const handle = await installCode(registry, {
      tools: declared, codeArtifact: descriptor,
      runtimeReleaseDigest: env.WEAVER_RUNTIME_RELEASE_DIGEST, compositionId: "fixture/v1",
    }, allowed);
    t.after(handle.release);
    return { ...handle, run: () => registry.snapshot().tools()[0].tool.execute({}) };
  };
  await assert.rejects(install({ ...a, digest: "sha256:" + "b".repeat(64) }), /not-approved/);
  await assert.rejects(install({ ...a, nodeVersion: "1.0.1" }), /incompatible/);
  assert.equal(requests.length, 0);
  const gate = Promise.withResolvers();
  gates.set("/" + a.digest.slice(7) + ".json", gate.promise);
  const firstAttempt = install(a);
  for (let n = 0; n < 100 && !requests.length; n++) {
    await new Promise(resolve => globalThis.setTimeout(resolve, 10));
  }
  await writeFile(env.WEAVER_ARTIFACT_APPROVALS, b.digest);
  gate.resolve();
  await assert.rejects(firstAttempt, /not-approved/);
  await writeFile(env.WEAVER_ARTIFACT_APPROVALS, [a.digest, b.digest].join("\n"));
  await assert.rejects(install(a, []), /artifact-tool-not-approved/);
  await assert.rejects(install(a, ["probe", "bar"], ["probe", "bar"]), /artifact-tool-missing/);
  const [one, two] = await Promise.all([install(a), install(b)]);
  assert.equal((await one.run()).output[0].text, "1.0.0");
  await one.release();
  assert.equal((await two.run()).output[0].text, "2.0.0");
  await two.release();
  await writeFile(env.WEAVER_ARTIFACT_APPROVALS, "");
  await assert.rejects(install(a), /not-approved/);
});

test("SIGTERM leaves an accepted Run alive until result delivery", { timeout: 18_000 }, async t => {
  const { spawn } = await import("node:child_process");
  const { randomUUID } = await import("node:crypto");
  const { setTimeout: delay } = await import("node:timers/promises");
  const tmp = await mkdtemp(join(tmpdir(), "weaver-inflight-"));
  const runtimeId = randomUUID();
  let started = false;
  let completed = false;
  const callbacks = createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = JSON.parse(Buffer.concat(chunks));
    if (body.events?.some(e => e.type === "run.started")) started = true;
    if (req.url.endsWith("/result")) completed = body.outcome === "succeeded";
    res.writeHead(204).end();
  });
  callbacks.listen(0, "127.0.0.1");
  await once(callbacks, "listening");
  const host = spawn(process.execPath, [fileURLToPath(new URL("src/host.mjs", import.meta.url))], {
    env: {
      PORT: "0", WEAVER_PLATFORM_TOKEN: "fixture", WEAVER_RUNTIME_ID: runtimeId, WEAVER_DATA_DIR: tmp,
      WEAVER_MODEL_MODE: "faux", WEAVER_FAUX_DELAY_MS: "2600", WEAVER_HOST_DRAIN_MS: "9000",
    }, stdio: ["ignore", "pipe", "pipe"],
  });
  const exited = once(host, "exit");
  t.after(async () => {
    if (host.exitCode === null) host.kill("SIGKILL");
    callbacks.close();
    await rm(tmp, { recursive: true, force: true });
  });
  const ready = await Promise.race([once(host.stdout, "data"), exited]);
  const { listening: port } = JSON.parse(String(ready[0]));
  assert.ok(port > 0);
  const digest = "sha256:" + "a".repeat(64);
  const accepted = await globalThis.fetch("http://127.0.0.1:" + port + "/runtime/v1/runs", {
    method: "POST", headers: { authorization: "Bearer fixture", "content-type": "application/json" },
    body: JSON.stringify({
      runId: randomUUID(), runtimeId, agentVersionId: randomUUID(), deploymentRevisionId: randomUUID(),
      input: { message: "hello" }, artifact: { digest, uri: "weaver-agent-data:" + digest, manifest: {} },
      callbackBaseUrl: "http://127.0.0.1:" + callbacks.address().port,
    }),
  });
  assert.equal(accepted.status, 202);
  for (let i = 0; !started && i < 100; i++) await delay(30);
  assert.ok(started);
  host.kill("SIGTERM");
  await delay(100);
  const duringDrain = await globalThis.fetch("http://127.0.0.1:" + port + "/runtime/v1/admission", {
    method: "POST", headers: { authorization: "Bearer fixture", "content-type": "application/json" }, body: "{}",
  });
  assert.equal(duringDrain.status, 503);
  const [code] = await exited;
  assert.equal(code, 0);
  assert.ok(completed);
});

test("missing snapshot directories can be fetched again or evicted without stranding capacity", async t => {
  const { env, a, b, requests } = await fixture(t);
  let now = Date.now();
  const cache = artifactCache({ ...env, WEAVER_ARTIFACT_IDLE_MS: 1000 }, sdk, () => now);
  const first = await cache.acquire(a, policy);
  const size = cache.stats().bytes;
  const dir = dirname(first.path);
  await unlock(dir);
  await rm(dir, { recursive: true });
  await assert.rejects(cache.acquire(a, policy), /artifact-cache-busy/);
  first.release();
  const recovered = await cache.acquire(a, policy);
  assert.equal(requests.length, 2);
  assert.equal(cache.stats().bytes, size);
  recovered.release();
  await unlock(dir);
  await rm(dir, { recursive: true });
  now += 2000;
  const other = await cache.acquire(b, policy);
  assert.equal(cache.stats().entries, 1);
  assert.equal(cache.stats().evictions, 1);
  other.release();
  assert.equal(cache.stats().active, 0);
});

test("recreate an empty cache root without replacing an active worker, and check harness on a hit", async t => {
  const { env, a, b, requests } = await fixture(t);
  const cache = artifactCache(env, sdk);
  const active = await cache.acquire(a, policy);
  await assert.rejects(cache.acquire({ ...a, harnessVersion: "1.4.0" }, policy), /incompatible/);
  assert.equal(requests.length, 1);
  await unlock(env.WEAVER_ARTIFACT_CACHE_DIR);
  await rm(env.WEAVER_ARTIFACT_CACHE_DIR, { recursive: true });
  await assert.rejects(cache.acquire(b, policy), /cache-busy/);
  active.release();
  (await cache.acquire(b, policy)).release();
  assert.equal(cache.stats().entries, 1);
  assert.equal(requests.length, 2);
  (await cache.acquire(a, policy)).release();
  assert.equal(requests.length, 3);
});

test("readiness requires the SDK and a working artifact worker", async t => {
  const { cp, symlink } = await import("node:fs/promises");
  const { pathToFileURL } = await import("node:url");
  const root = await mkdtemp(join(tmpdir(), "weaver-image-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const app = join(root, "tools", "host");
  await mkdir(join(app, "src"), { recursive: true });
  await symlink(fileURLToPath(new URL("node_modules", import.meta.url)), join(app, "node_modules"));
  for (const name of ["code-artifact.mjs", "artifact-cache.mjs"]) {
    await cp(new URL("src/" + name, import.meta.url), join(app, "src", name));
  }
  const module = pathToFileURL(join(app, "src", "code-artifact.mjs")).href;
  assert.equal(await (await import(module)).artifactReady(), false);
  await mkdir(join(root, "packages"));
  await symlink(fileURLToPath(new URL("../../packages/agent-release", import.meta.url)), join(root, "packages/agent-release"));
  const image = await import(module + "?sdk");
  assert.equal(await image.artifactReady(), false);
  await cp(new URL("src/artifact-worker.mjs", import.meta.url), join(app, "src/artifact-worker.mjs"));
  assert.equal(await image.artifactReady(), true);
});

test("concurrent cold acquisitions share one staging slot", async t => {
  const { env, a, b } = await fixture(t);
  let pending = 0;
  let peak = 0;
  const cache = artifactCache(env, { ...sdk, async unpackCodeArtifact(...args) {
    peak = Math.max(peak, ++pending);
    try {
      await new Promise(resolve => globalThis.setTimeout(resolve, 50));
      return await sdk.unpackCodeArtifact(...args);
    } finally { pending--; }
  } });
  const handles = await Promise.all([cache.acquire(a, policy), cache.acquire(b, policy)]);
  handles.forEach(handle => handle.release());
  assert.equal(peak, 1);
});

test("tiny files consume blocks and an oversized cold snapshot is refused before unpack", async t => {
  const { env, a } = await fixture(t);
  const root = env.WEAVER_ARTIFACT_CACHE_DIR;
  const snapshot = join(root, "a".repeat(64) + "-" + "b".repeat(64));
  await mkdir(snapshot, { recursive: true });
  for (let i = 0; i < 128; i++) await writeFile(join(snapshot, String(i)), "x");
  const cache = artifactCache({ ...env, WEAVER_ARTIFACT_CACHE_BYTES: 128 * 1024 }, sdk);
  (await cache.acquire(a, policy)).release();
  assert.equal(cache.stats().evictions, 1);
  assert.ok(cache.stats().bytes >= 4096);
  const tiny = artifactCache({ ...env, WEAVER_ARTIFACT_CACHE_BYTES: 4096 }, sdk);
  await assert.rejects(tiny.acquire(a, policy), /artifact-cache-full/);
  assert.deepEqual(await readdir(root), []);
});
