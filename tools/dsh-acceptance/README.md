# Paired Pi and DSH Direct Host probe (#68)

Run the real Pi Durable Host and DeepSeek Harness CLI through one Weaver Java platform and PostgreSQL database. Both deployments use the same Agent ID, tool-free definition, prompt, input and expected randomized answer. The probe explicitly selects the Pi Deployment ID, switches to the DSH ID and switches back to Pi using a single Invoker credential. It submits the second Turn of an original Pi Conversation while DSH is selected for new work and verifies the original Revision and retained assistant message.

The Java probe provider requires both the `local` profile and `weaver.platform.dsh-probe.enabled=true`. It claims only a loopback HTTP registration with exact adapter version `dsh-headless-0.2.2-rc.5`, capability `dsh-probe` and no execution binding. It shares the platform's HTTP catalog and admission transport. Separate runtime IDs, releases, publications and Deployments preserve each provider's identity.

## Run locally

Use Java 21, Node 24.20.0, Docker with a cached `postgres:16` image and a separately installed DSH CLI 0.2.2-rc.5. Point the variable at the absolute CLI executable or its package bin link. Shell wrappers relying on your current HOME will fail because the probe replaces it. From the repository root run:

```sh
npm ci --prefix tools/pi-durable-host-admission --ignore-scripts --omit=dev --no-fund --no-audit
./mvnw -B -f apps/platform-api/pom.xml -DskipTests package
WEAVER_DSH_BIN=/absolute/path/to/node_modules/.bin/dsh node tools/dsh-acceptance/smoke.mjs
```

The probe creates disposable PostgreSQL and API instances and binds HTTP listeners to loopback. Pi uses a simulated OpenAI-compatible SSE endpoint. DSH receives a new HOME, DSH_HOME and working directory per invocation, synthetic credentials and a local Messages SSE endpoint. On macOS it also uses sandbox-exec to restrict outbound networking. On other systems run in an isolated test environment with outbound traffic disabled. DSH can call the model more than once, including for session titles. Checks use randomized markers, committed CLI final events and platform Run IDs instead of assuming one model request.

## Coverage

| Behavior | Evidence |
|---|---|
| Tool-free execution and replay | Both providers receive the published prompt and input and return the expected text. Each retry returns the original Run ID. The events include completion. |
| Explicit switch and rollback | The same Invoker uses Pi, DSH, then Pi. Both Pi Turns remain bound to the original Revision. |
| Capability mismatch | Publishing a Pi-only codeArtifact or requesting undeclared tools, including MCP, skill and structured-output tool names, fails before DSH execution. |
| In-flight cancellation | A separate DSH process reaches a blocked model request. The cancellation callback settles the Run and the model connection closes. |
| DSH Skills, MCP, native schema-constrained generation, private code bundles | Unsupported by this probe. Rejecting tool names only verifies the tool allowlist. |
| Automatic same-address revision switching, DSH session migration, durable recovery and production isolation | Unverified. |

Only synthetic test inputs are accepted. Never use the fixture as a production Host. The separate `pnpm smoke:agent-release` exercise covers private Pi extensions and MCP.
