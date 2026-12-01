# pi-durable runtime contract fixtures

Real wire bodies captured from the isolated pi-durable host
(`tools/pi-durable-host-admission`), consumed by
`PiDurableRuntimeContractTest` in `apps/platform-api`.

Regenerate from the host directory:

```sh
WEAVER_FIXTURE_DIR=../../tests/fixtures/pi-durable-runtime npm run smoke:contract
```

The fixtures are committed so the Java build fails when the host's wire output
drifts from what the control plane ingests (`RunAccepted`, `RunEvent`,
`RunResult`).
