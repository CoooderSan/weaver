# DSH Direct Host acceptance probe (#68)

Run the real DeepSeek Harness CLI in an isolated test home through Weaver's public registration, publication, admission, Invoker, event and cancellation APIs. The Java provider requires both the `local` profile and `weaver.platform.dsh-probe.enabled=true`. It claims only a loopback HTTP registration with the exact adapter version `dsh-headless-0.2.2-rc.5`, capability `dsh-probe` and no existing execution binding. It reuses the platform's HTTP catalog and admission transport. The test creates the registration, catalog and receipt for this process only.

Use Java 21, Node 24.20.0, Docker with a cached `postgres:16` image and a separately installed DSH CLI 0.2.2-rc.5. Point the variable at the absolute CLI executable or its package bin link. Shell wrappers that rely on your current HOME will fail because the probe replaces it. From the repository root run the following.

```sh
./mvnw -B -f apps/platform-api/pom.xml -DskipTests package
WEAVER_DSH_BIN=/absolute/path/to/node_modules/.bin/dsh node tools/dsh-acceptance/smoke.mjs
```

The probe creates disposable PostgreSQL and API instances and binds all HTTP listeners to loopback. DSH receives a new HOME, DSH_HOME and working directory per invocation, synthetic credentials and a loopback Messages SSE endpoint. On macOS it also uses sandbox-exec to restrict outbound networking. On other systems run in an isolated test environment with outbound traffic disabled. DSH may call the model more than once, including for session titles. Checks use randomized input and output, committed final CLI events and platform Run IDs instead of assuming one model request.

| Behavior | Coverage |
|---|---|
| Tool-free declarative Agent | DSH receives the approved prompt and input, the Invoker sees its answer and replays the same Run |
| Capability mismatch | Publishing with an undeclared tool is rejected before execution |
| Cancellation | A separate DSH process reaches a blocked model request. The cancellation callback settles the Run and releases the connection |
| Skills, MCP, native structured output, private code bundles | Unsupported in this probe |
| Durable recovery, revision switching, approvals, production isolation and credentials | Unverified |

Only synthetic test inputs are accepted. Never use this fixture as a production Host. It does not grant arbitrary Agent execution or claim Pi capabilities. The paired Pi baseline remains `pnpm smoke:agent-release`.
