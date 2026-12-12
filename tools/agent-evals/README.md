# Weaver Agent evals

Standalone regression evals for Weaver Agents. Select a test Deployment, re-run a
fixed synthetic case suite through the public Run API, and inspect per-case
pass/fail evidence (status, output, Deployment Revision, Run ID, and a link to
the existing Run details page). When a case must prove tool use, assertions read
call records from the in-repo test MCP Server instead of trusting model text.

This package follows the same authoring shape as
[Pi Evals](https://github.com/earendil-works/pi/tree/main/packages/evals) and
uses a [vitest-evals custom harness](https://vitest-evals.sentry.dev/docs/harnesses/custom/).
It is **not** part of the pnpm workspace (same isolation pattern as
`tools/pi-durable-host-admission`). The documented baseline runtime pin is
**Pi Durable 1.3.0** (`pi-durable-1.3.0`).

## Layout

| Path | Role |
| --- | --- |
| `src/harness.ts` | vitest-evals `createHarness` adapter over the Weaver Run API |
| `src/client.ts` | Create/get Run helpers (`by-key` or Deployment ID) |
| `src/mcp-server.ts` | Synthetic streamable-http MCP Server with call recording |
| `src/cases.ts` | Fixed synthetic suite (runtime source of truth) |
| `cases/baseline.suite.json` | Generated snapshot of `selectBaselineCases({ includeMcp: true })` |
| `recipes/eval-deployment.mjs` | Same-Deployment recipe for two greetings + `lookup_synthetic` |
| `src/report.ts` | Per-case pass/fail report + `.eval/report.*` writers |
| `evals/baseline.eval.ts` | Live suite (`npm run eval`) |
| `test/*.test.ts` | Offline unit tests (`npm test`) |

## Install

```bash
cd tools/agent-evals
npm install
```

## Offline verification

```bash
npm test
npm run typecheck
# or
npm run verify
# regenerate cases/baseline.suite.json after editing src/cases.ts
npm run generate:baseline-suite
```

These tests mock the Run API and exercise the MCP recorder locally. They do not
need Docker, the Java control plane, or model credentials.

## Live eval against a test Deployment

The in-repo `hello-world` local-dev Deployment only covers the two greeting
cases. To run the full three-case suite against **one** Deployment, use the
recipe (starts PostgreSQL, the control plane, the Pi durable host, the test MCP
Server, and publishes the eval agent):

```bash
# from tools/agent-evals; leave this process running
npm run prepare-eval-deployment
# writes tools/agent-evals/.eval/live.env (gitignored)
```

Then, in another terminal:

```bash
cd tools/agent-evals
set -a && . .eval/live.env && set +a
npm run eval
```

The recipe targets `WEAVER_DEPLOYMENT_ID` + `WEAVER_INVOKER_CREDENTIAL` so
create uses `POST /api/v1/invocations/by-id/{id}/runs?waitSeconds=…` (default
`WEAVER_EVAL_WAIT_SECONDS=30`). Reading the Run is **not** an invocations
by-key/by-id GET; the client calls `GET /api/v1/runs/{id}` and
`GET /api/v1/runs/{id}/events` with `X-Weaver-Invoker-Credential` and no
Bearer. `WEAVER_TOKEN` remains required for Runtime metadata (`getRuntime`)
and for the default management create path.

Manual env (exactly one of `WEAVER_INVOCATION_KEY` or `WEAVER_DEPLOYMENT_ID`):

```bash
export WEAVER_API_BASE_URL=http://127.0.0.1:18080
export WEAVER_TOKEN=local-user-token
export WEAVER_DEPLOYMENT_ID=...          # or WEAVER_INVOCATION_KEY=agent-evals-baseline
# optional: WEAVER_CONSOLE_BASE_URL=http://127.0.0.1:5173
# optional: WEAVER_EVAL_BASELINE_RUNTIME=pi-durable-1.3.0
# optional: WEAVER_EVAL_RUN_TIMEOUT_MS=120000 (1–165000; covers create+waitSeconds+poll+record reads)
# optional: WEAVER_EVAL_POLL_MS=1000 (must be a positive integer when set)
# optional: WEAVER_EVAL_WAIT_SECONDS=30 (0–30; truncated to remaining budget; 0 means poll with GET)
# optional: WEAVER_INVOKER_CREDENTIAL=wvk_... switches create onto
# POST /api/v1/invocations/by-key|by-id/.../runs?waitSeconds= and reads onto
# GET /api/v1/runs/{id} with X-Weaver-Invoker-Credential and no Bearer.

npm run eval
```

Greeting cases still match `Hello, world!`. The MCP case requires the tool
result `source` (`weaver-agent-evals`), which is not in the input.

### MCP evidence cases

Start the test MCP Server (fixed port so a Deployment can mount it):

```bash
npm run start-mcp
# listens on WEAVER_EVAL_MCP_PORT (default 19090)
```

Mount `http://127.0.0.1:19090` on the test Deployment with `mcpServers[].id`
`eval-recorder` and tool allowlist `lookup_synthetic`. On the Pi durable host,
opt that recorder in by binding its `mcpServers[].id` to the exact mounted URL
(a bare id is not enough):

```bash
export WEAVER_MCP_SEND_RUN_ID=eval-recorder=http://127.0.0.1:19090
```

`recipes/eval-deployment.mjs` sets that host env, declares
`mcp__eval-recorder__lookup_synthetic` on an isolated composition, and writes
the same URL into `WEAVER_EVAL_MCP_BASE_URL`. See `recipes/README.md`.

Default is off: other MCP servers on the same host do not receive
`X-Weaver-Run-Id` unless their id **and** normalized URL match. Then:

```bash
export WEAVER_EVAL_MCP_BASE_URL=http://127.0.0.1:19090
npm run eval
```

Without `WEAVER_EVAL_MCP_BASE_URL`, MCP-backed cases are **not executed**. They still
appear in the suite report as `[NOT EXECUTED]` (not as a pass) so a greeting-only
run cannot hide a missing MCP case. Greeting cases can still pass on their own.

## Reports

Each live run prints a per-case summary and writes:

- `.eval/cases.<batchId>.jsonl` — per-case rows for this CLI batch (fork workers share it)
- `.eval/report.txt` / `.eval/report.json` — suite summary for this process
- `.eval/report.<batchId>.txt` / `.eval/report.<batchId>.json` — the same summary under a
  batch-scoped name so concurrent CLI processes sharing a directory stay distinct

Each `npm run eval` process begins a new `WEAVER_EVAL_BATCH_ID` and only reads/writes
that batch's JSONL. A second process no longer truncates the first process's collector.

Case rows are reconciled with Vitest outcomes before writing the suite report: if JSONL
recorded `passed=true` but the matching Vitest test later failed (or exited non-zero),
the written report marks that case failed so report artifacts match the process conclusion.
Each batch always writes its own report artifacts (including Vitest collection-phase
failures with zero executed tests) so a prior green `report.json` is not reused.

Same-batch cases must share one Deployment Revision; a later different revision
fail-closes the suite. Each case requires a Run-bound `runtimeId`. Platform Run
projections do not snapshot `adapterVersion`; live registry reads are **not** treated
as proven execution-version evidence. The report records the configured baseline
(`WEAVER_EVAL_BASELINE_RUNTIME`, default `pi-durable-1.3.0`) separately from
`executed=` (proven adapterVersion, or `unproven`). A live registry version is never
shown as this Run's execution version.

If `await run()` throws after a Run was created (timeout, later poll failure, or MCP
recorder read failure), the case still fails and the report keeps the known Run ID,
Deployment Revision, details link, and the specific error. Errors with no known Run
do not invent IDs.

`vitest --retry` records every attempt into the batch JSONL, but the suite report keeps
**only the final attempt** per case id so pass/fail matches the Vitest conclusion. Earlier
attempts remain on that row as `attempts` (real Run ids only; nothing is invented).
An unhandled suite error writes `_suite_unhandled_error` even when other cases passed.

MCP cases require call-time attribution to this Run and a tool-result marker that is
not present in the input (`lookup_synthetic` `source`: `weaver-agent-evals`). Echoing
the prompt or restating `rec-synthetic-42` is not a pass. The test MCP recorder stamps
`tools/call` from the runtime `X-Weaver-Run-Id` header only; `?runId=` filters
`/__eval__/calls` reads and cannot override attribution. Subset matches on tool
name/arguments alone never pass. Foreign-Run and unattributed records are ignored.
A timed-out Run that keeps calling MCP cannot satisfy a later case.

Concurrent eval CLI processes may share one test MCP recorder. The harness never
clears all recorder rows; it only counts calls attributed to the current Run ID.

`WEAVER_EVAL_RUN_TIMEOUT_MS` must be a positive integer up to 165000 when set
(the 180s Vitest `testTimeout` minus a 15s cleanup/report reserve; default
120000). That budget includes create POST, `waitSeconds` (0–30, truncated to
remaining whole seconds), Run GET/poll, and MCP record reads. Create and poll
share one timer started before create. After a Run id is returned, later
timeouts keep Run/Revision/link; a create that never returns an id does not
invent one. Polling sleeps at most the remaining budget, does not GET past the
deadline, and aborts slow GET/body reads. MCP record HTTP/body reads use leftover
case budget; missing records fail the case. `WEAVER_EVAL_POLL_MS` must be a
positive integer up to Node's 32-bit timer maximum (`2^31-1`).
`WEAVER_EVAL_WAIT_SECONDS` may be `0` (create, then poll with GET).
Credentials stay in the process environment and are not written into Vitest config.

Details links use `{WEAVER_CONSOLE_BASE_URL}/runs/{runId}` when that env var is
set. They are omitted when unset — the tool never falls back to the API origin.

## Safety

- Case fixtures use synthetic identifiers only.
- Reports never include bearer tokens or secret material.
- Eval credentials stay in the process environment; they are not copied into Vitest config.
- Do not point this tool at production Deployments that carry real business data.
