# Agent evals test Deployment recipe

`hello-world` from `scripts/local-dev.mjs` only answers `Hello, world!` and has
no MCP mount. The three-case baseline suite needs **one** Deployment that:

- returns exactly `Hello, world!` for empty greeting input
- calls `lookup_synthetic` for `rec-synthetic-42` and answers with the tool
  result JSON (`source=weaver-agent-evals`)

This directory is that recipe. It does not change the shared default
composition.

## What it starts

| Piece | Default | Notes |
| --- | --- | --- |
| PostgreSQL | Docker `postgres:16` on a loopback port | Same pattern as `scripts/local-dev.mjs` |
| Control plane | `http://127.0.0.1:18080` | `apps/platform-api` `spring-boot:run`, local profile |
| Pi durable host | `http://127.0.0.1:8092` | Isolated composition `agent-evals-baseline` |
| Test MCP | `http://127.0.0.1:19090` | `npm run start-mcp` in this package |
| Deployment | invocation key `agent-evals-baseline` | `mcpServers[].id=eval-recorder` |

Host env that forwards Run identity (id **and** exact URL; a bare id is ignored):

```bash
WEAVER_MCP_SEND_RUN_ID=eval-recorder=http://127.0.0.1:19090
WEAVER_COMPOSITION_TOOLS=mcp__eval-recorder__lookup_synthetic
```

The loopback model does not need a vendor key. Empty/`{}` user turns answer
`Hello, world!`. User turns that contain `rec-synthetic-42` emit a `codemode`
call to `tools["mcp__eval-recorder__lookup_synthetic"]` (bracket access, because
a dotted `eval-recorder` id would be parsed as subtraction), then return the
tool text.

## Run

```bash
cd tools/agent-evals
npm run prepare-eval-deployment
```

Leave that process running. It writes gitignored `.eval/live.env` with
`WEAVER_DEPLOYMENT_ID` + `WEAVER_INVOKER_CREDENTIAL` (the by-id waitSeconds
path). In another terminal:

```bash
cd tools/agent-evals
set -a && . .eval/live.env && set +a
npm run eval
```

Ctrl+C the recipe to stop PostgreSQL, the API, the host, and the test MCP.
