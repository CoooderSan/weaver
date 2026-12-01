/**
 * In-container isolation probe.
 *
 * Prints a machine-readable receipt of what this process can and cannot do:
 * whether egress is possible, whether the root filesystem is writable, which
 * capabilities are held, and which user it runs as. The host image is expected
 * to run with --network none --read-only --cap-drop ALL --security-opt
 * no-new-privileges --user node.
 */
import { readFileSync, writeFileSync, rmSync } from "node:fs";
import { execSync, spawn } from "node:child_process";

const receipt = {
  capturedAt: new Date().toISOString(),
  node: process.version,
  uid: process.getuid?.() ?? null,
  gid: process.getgid?.() ?? null,
  checks: {},
};

// 1. Egress: no route out of the container.
try {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 3000);
  const response = await fetch("https://registry.npmjs.org/", { signal: controller.signal });
  clearTimeout(timer);
  receipt.checks.egress = { blocked: false, status: response.status };
} catch (error) {
  receipt.checks.egress = { blocked: true, error: String(error?.cause?.code ?? error?.name ?? error).slice(0, 120) };
}

// 2. Root filesystem: /app must be read-only, /data must be writable.
try {
  writeFileSync("/app/.write-probe", "x");
  rmSync("/app/.write-probe", { force: true });
  receipt.checks.rootFilesystem = { readOnly: false };
} catch (error) {
  receipt.checks.rootFilesystem = { readOnly: true, error: String(error?.code ?? error).slice(0, 80) };
}
try {
  writeFileSync("/data/.write-probe", "x");
  rmSync("/data/.write-probe", { force: true });
  receipt.checks.dataVolume = { writable: true };
} catch (error) {
  receipt.checks.dataVolume = { writable: false, error: String(error?.code ?? error).slice(0, 80) };
}

// 3. Capabilities: an empty bounding and effective set.
try {
  const status = readFileSync("/proc/self/status", "utf8");
  const field = (name) => (status.match(new RegExp(`^${name}:\\s*(.*)$`, "m")) ?? [])[1]?.trim() ?? null;
  receipt.checks.capabilities = {
    capEff: field("CapEff"),
    capBnd: field("CapBnd"),
    noNewPrivs: field("NoNewPrivs"),
  };
} catch (error) {
  receipt.checks.capabilities = { error: String(error?.message ?? error).slice(0, 80) };
}

// 4. No privilege escalation helper and no shell reachable from the app user.
try {
  execSync("id -u", { stdio: "pipe" });
  receipt.checks.shell = { available: true };
} catch {
  receipt.checks.shell = { available: false };
}

// 5. The real workload: the host must start under this profile and serve /health
// on loopback even though it cannot reach anything outside the container.
if (process.env.WEAVER_ISOLATION_PROBE_HOST === "1") {
  const port = 8099;
  const child = spawn(process.execPath, ["src/host.mjs"], {
    env: { ...process.env, PORT: String(port), WEAVER_DATA_DIR: "/data", WEAVER_PLATFORM_TOKEN: "probe" },
    stdio: ["ignore", "pipe", "pipe"],
  });
  let output = "";
  child.stdout.on("data", (chunk) => (output += chunk));
  child.stderr.on("data", (chunk) => (output += chunk));
  const deadline = Date.now() + 20000;
  let health = null;
  while (Date.now() < deadline) {
    try {
      const response = await fetch(`http://127.0.0.1:${port}/health`);
      if (response.ok) { health = await response.json(); break; }
    } catch { /* still starting */ }
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
  receipt.checks.host = health
    ? { started: true, status: health.status, modelMode: health.modelMode, liveRuns: health.liveRuns }
    : { started: false, log: output.slice(-300) };
  child.kill("SIGKILL");
}

console.log(JSON.stringify(receipt, null, 2));
