# pi-durable host (admission candidate)

Isolated runtime-host candidate for `@earendil-works/pi-durable@1.3.0`.

- **Not** part of the pnpm workspace and **absent** from every workspace manifest/lockfile.
- Treated as `design-only` until `docs/pi-durable-admission-checklist.md` (PI-02) is signed.
- Implements the Weaver runtime adapter surface (`/runtime/v1/*`) on top of a pi-durable
  `Harness`, plus an MCP bridge that registers remote MCP tools as `callers: ["tools"]`.

Model modes (`WEAVER_MODEL_MODE`):

- `faux` (default): `@earendil-works/pi-ai/providers/faux` scripts a real provider pipeline
  locally — one `codemode` call into the first bridged MCP tool, then a final answer.
- `stub`: plain `Models` stub, no tool loop.
- `loopback`: a real HTTP provider path. `createProvider` + `openAICompletionsApi` point at a local
  OpenAI-compatible SSE server (`WEAVER_LOOPBACK_BASE_URL`), exercising request building and SSE parsing
  without a vendor key.
- `real`: the vendor provider itself. `deepseekProvider()` reads `DEEPSEEK_API_KEY` from the host
  environment and `WEAVER_MODEL_ID` (default `deepseek-flash`); credentials never enter a Run payload.

Every `/runtime/v1/*` call (including reads and `cancel`) requires
`Authorization: Bearer $WEAVER_PLATFORM_TOKEN`; `/health` stays open for probes.
Run-payload `mcpServers[].auth.headers` may not set `Authorization`, `Host`,
`Content-Length`, `Connection`, `Transfer-Encoding`, `Upgrade`, `TE`, or
`X-Weaver-Run-Id`, and `toolAllowlist` is re-checked on every tool call.

`X-Weaver-Run-Id` is **off by default**. Set `WEAVER_MCP_SEND_RUN_ID` to
`id=url` pairs (or a JSON array of `{ "id", "url" }`) that bind a
`mcpServers[].id` to that server's exact normalized URL. A bare id is not
opt-in. The eval recorder must be listed as `eval-recorder=http://127.0.0.1:19090`
(matching the mounted URL). Other remotes on the same host, plus
`initialize` / `tools/list` / teardown, never receive the header. Requests that
carry the header do not follow redirects. `mcpServers[].auth.headers` may not set
`X-Weaver-Run-Id`. `registerMcpTools` still takes `{ runId }` as the fourth
argument. Recovery uses the same env.

Run the protocol smoke test (faux model + fake MCP server, no network):

```sh
npm install
npm run smoke           # codemode -> MCP tool -> final answer
npm run smoke:restart   # hard-kill mid-run, restart, result still delivered
npm run smoke:retry     # callback 503s, bounded retry, result still delivered
npm run smoke:loopback  # local OpenAI-compatible SSE provider
npm run smoke:contract  # validate real bodies against the repository JSON Schema
npm run smoke:health    # readiness -> draining, new work rejected with 503
npm run smoke:loopback-mcp  # mixed opt-in: tools/call sends this Run ID only to listed servers
npm run smoke:submit    # committed RunSubmit fixture accepted; malformed bodies 422
npm run smoke:multiturn # two Runs on one conversationId share storage; turn 2 sees turn 1
npm run smoke:loopback-durable  # multi-turn + tool + hard-kill recovery over real HTTP
npm run smoke:observability  # operator view of runs/conversations across a restart

npm run smoke:all       # run every smoke and write smoke-report.json
npm run smoke:isolation # loopback-only bind and conversationId path-traversal rejection
npm run smoke:mcp-contract  # mcpServers contract shape, toolAllowlist and secretRef
npm run smoke:runtime-auth  # every /runtime/v1 surface needs the platform bearer
npm run smoke:agent         # the admitted agent prompt drives the model; a tampered document is refused
npm run smoke:concurrency   # eight Runs in flight; results never cross identities
npm run smoke:catalog       # the runtime advertises its compositions and a stable host lineage
npm run smoke:admission     # the host admits a revision and returns a verifiable receipt
npm run smoke:secret-scan   # a credential in the answer is redacted before delivery
npm run smoke:budget        # the admitted policy bounds a Run; workspace files become artifacts
npm run smoke:real-multiturn  # two real turns on one conversationId (needs DEEPSEEK_API_KEY)
npm run smoke:real      # DeepSeek + a real GitLab MCP server (needs DEEPSEEK_API_KEY, GITLAB_PERSONAL_ACCESS_TOKEN)
npm run smoke:real-chain  # a real two-tool chain (search then read) against the real GitLab
npm run smoke:real-grafana  # DeepSeek + real Grafana through the in-repo read-only adapter
```
