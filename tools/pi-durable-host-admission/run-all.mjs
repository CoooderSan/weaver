/**
 * Runs every smoke, captures the JSON it prints, and writes one report.
 * The report is what a reviewer reads instead of tailing eleven terminals.
 */
import { spawn } from "node:child_process";
import { mkdirSync, writeFileSync } from "node:fs";
import { dirname } from "node:path";

const SMOKES = [
  ["smoke.mjs", "codemode tool call reaches an MCP tool and the final answer comes back"],
  ["smoke-restart.mjs", "a hard kill mid-run resumes and still delivers the terminal result"],
  ["smoke-retry.mjs", "platform 503s are retried with backoff and the result still lands"],
  ["smoke-loopback.mjs", "a real HTTP provider request and SSE parse produce the answer"],
  ["smoke-loopback-mcp.mjs", "loopback MCP mixed opt-in: tools/call sends this Run ID only to opted-in servers"],
  ["smoke-loopback-durable.mjs", "multi-turn context plus a tool plus a hard-kill recovery on one chain"],
  ["smoke-multiturn.mjs", "turn two receives turn one's transcript from conversation storage"],
  ["smoke-contract.mjs", "real callback bodies validate against the repository JSON Schema"],
  ["smoke-health.mjs", "readiness reports ready then draining and rejects new work"],
  ["smoke-submit.mjs", "the RunSubmit fixture is accepted and malformed bodies get 422"],
  ["smoke-observability.mjs", "runs and conversations stay visible across a restart"],
  ["smoke-isolation.mjs", "the process binds loopback only and rejects conversationId path traversal"],
  ["smoke-mcp-contract.mjs", "mcpServers follows RuntimeRemoteMcpServer: allowlist enforced, secretRef fails closed"],
  ["smoke-mcp-session.mjs", "a stateful MCP server still yields tools because the session id is carried"],
  ["smoke-mcp-run-id-header.mjs", "X-Weaver-Run-Id is opt-in per id+normalized URL; same id different endpoint stays off"],
  ["smoke-mcp-teardown.mjs", "each MCP RPC deletes its session; abort cancels an in-flight POST; 405 keeps tools; non-405 teardown keeps tool results"],
  ["smoke-mcp-is-error.mjs", "an MCP isError result is not returned to codemode as ordinary success text"],
  ["smoke-runtime-auth.mjs", "every runtime surface requires the platform bearer while /health stays open"],
  ["smoke-agent.mjs", "the admitted agent document drives the model request and a tampered one is refused"],
  ["smoke-concurrency.mjs", "eight Runs in flight keep their own results and never cross identities"],
  ["smoke-catalog.mjs", "the runtime advertises what it can run and keeps its lineage across a restart"],
  ["smoke-admission.mjs", "the host admits a revision, returns a verifiable receipt and refuses a foreign lineage"],
  ["smoke-admission-receipt-shared.mjs", "S2: replica B hydrates the admission receipt replica A wrote via platform PG"],
  ["smoke-lineage-shared.mjs", "S3: dual replicas hydrate one canonical host lineage from the platform projection"],
  ["test-storage-handle-cache.mjs", "S1/S4: same-pid conversationId reuses Pool and records open-session latency"],
  ["smoke-secret-scan.mjs", "a credential echoed by the model is redacted before the result leaves the host"],
  ["smoke-budget-artifacts.mjs", "the admitted policy bounds a Run and its workspace files become artifacts"],
  ["smoke-pg-storage.mjs", "two replicas share one durable journal and mint distinct ids"],
  ["smoke-shared-conversation.mjs", "a turn taken on one replica continues on another with the same history"],
  ["smoke-turn-lease.mjs", "one conversation runs one turn at a time; different conversations stay parallel"],
  ["smoke-replica-failover.mjs", "a replica killed mid-turn does not take the conversation with it"],
  ["smoke-heartbeat.mjs", "the runtime reports itself to the platform so the console can see it"],
];

// The real end-to-end smoke needs vendor credentials, so it only joins the run when
// they are present. Everything else is credential-free.
if (process.env.DEEPSEEK_API_KEY) {
  SMOKES.push(["smoke-real-multiturn.mjs", "two turns on one conversationId recall a fact the client never re-sent"]);
}
if (process.env.DEEPSEEK_API_KEY && process.env.GITLAB_PERSONAL_ACCESS_TOKEN) {
  SMOKES.push(["smoke-real.mjs", "DeepSeek plus a real GitLab MCP server reach the real GitLab backend"]);
  SMOKES.push(["smoke-real-chain.mjs", "a real model plans and runs a two-tool chain against the real GitLab"]);
}
if (process.env.DEEPSEEK_API_KEY && process.env.GRAFANA_URL && process.env.GRAFANA_TOKEN) {
  SMOKES.push(["smoke-real-grafana.mjs", "DeepSeek lists real Grafana datasources through the in-repo read-only adapter"]);
}

/**
 * 从子进程 stdout 提取 smoke 汇总 JSON
 *
 * 部分存储路径会先打 NDJSON 观测行（如 weaver.storage.open_session），再打印
 * pretty-printed 汇总对象。从第一个 "{" 整段 JSON.parse 会因 Extra data 失败，
 * 导致 exit 0 仍被记 FAIL。从末尾逐个 "{" 尝试解析后缀，命中最后一段合法对象。
 *
 * @param {string} out 子进程完整 stdout，可空
 * @returns {object|null} 解析到的汇总对象；无法解析时返回 null
 */
function parseSmokeBody(out) {
  const text = String(out ?? "").trim();
  if (!text) return null;
  for (let i = text.lastIndexOf("{"); i >= 0; i = i > 0 ? text.lastIndexOf("{", i - 1) : -1) {
    try {
      return JSON.parse(text.slice(i));
    } catch {
      // 该 "{" 起的后缀不是完整 JSON（或夹杂后续内容），继续向前找
    }
  }
  return null;
}

/**
 * 跑单个 smoke 脚本并捕获 stdout 汇总
 *
 * @param {string} file 相对本目录的 smoke 脚本文件名
 * @returns {Promise<{ file: string, code: number|null, body: object|null, stderr: string }>}
 */
function run(file) {
  return new Promise((resolve) => {
    const child = spawn(process.execPath, [file], { stdio: ["ignore", "pipe", "pipe"] });
    let out = "";
    let err = "";
    child.stdout.on("data", (chunk) => (out += chunk));
    child.stderr.on("data", (chunk) => (err += chunk));
    child.on("close", (code) => {
      resolve({ file, code, body: parseSmokeBody(out), stderr: err.slice(0, 400) });
    });
  });
}

const results = [];
for (const [file, proves] of SMOKES) {
  const started = Date.now();
  const result = await run(file);
  results.push({
    smoke: file,
    proves,
    ok: result.code === 0 && result.body?.ok === true,
    durationMs: Date.now() - started,
    assertions: result.body ?? null,
    stderr: result.code === 0 ? undefined : result.stderr,
  });
  console.error(`${result.code === 0 && result.body?.ok ? "ok  " : "FAIL"} ${file}`);
}

const report = {
  capturedAt: new Date().toISOString(),
  node: process.version,
  total: results.length,
  passed: results.filter((entry) => entry.ok).length,
  failed: results.filter((entry) => !entry.ok).map((entry) => entry.smoke),
  results,
};
const target = process.env.WEAVER_SMOKE_REPORT ?? "smoke-report.json";
mkdirSync(dirname(target), { recursive: true });
writeFileSync(target, JSON.stringify(report, null, 2) + "\n");
console.log(JSON.stringify({ total: report.total, passed: report.passed, failed: report.failed }, null, 2));
process.exit(report.failed.length === 0 ? 0 : 1);
