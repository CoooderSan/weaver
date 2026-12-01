# Echo agent (minimal demo)

A provider-neutral demo agent that exercises Weaver's immutable, digest-addressed agent document.

## What it shows

- `agent-document.json` — a canonical, immutable agent document:
  - `kind: agent-data`, `schemaVersion: 1`
  - `compositionId: provider-neutral/echo/v1`
  - a prompt, a tool (`read_value`), and input/output JSON schemas
- `validate.mjs` — canonicalizes the document, computes its digest, and verifies it against an
  operator approval using the `@ecochain/weaver-agent-release` SDK.

## Run

```bash
node validate.mjs
```

It prints the canonical document location, the agent digest, and the immutable artifact URI
(`weaver-agent-data:sha256:…`) that the platform uses to address this version.

The echo agent is intentionally minimal: it returns the supplied value unchanged. Real agents add
tools and schemas through the same document contract, and the host enforces schemas and tool
capabilities at execution time.
