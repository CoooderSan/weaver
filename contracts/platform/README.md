# Weaver Platform contracts

This directory is the cross-language source of truth for the Weaver control
plane and its Runtime Adapter boundary.

- `openapi.yaml` defines the HTTP resources and operations.
- [Decision support](decision-support.md) covers the decision record
  endpoints defined by `schemas/decision-records.schema.json`.
- `schemas/platform-api.schema.json` owns public control-plane resource shapes.
- `schemas/runtime-adapter.schema.json` owns Runtime registration, dispatch,
  callback, event, result, and Studio metadata shapes.

Java and TypeScript code may expose language-specific domain models, but wire
types must be generated from or validated against these versioned schemas.
Provider SDK types and Agent-specific business fields belong behind the Runtime
Adapter boundary and must not be added to these contracts.

## Read projections

`GET /api/v1/runs` returns `RunCollection` with payload-free `RunSummary`
items and an explicit nullable `nextCursor`. All filters combine with AND:
exact Run/Agent/Deployment/Runtime IDs, status, inclusive `createdAfter` and
exclusive `createdBefore`. Page size defaults to 25 and is bounded to 1–100.
Results use descending `(createdAt,id)` keyset order. The versioned opaque cursor
is bound to normalized filters, not page size; it is not a snapshot or an
authorization token. A changed filter requires starting from the first page.
Malformed, duplicate or unknown query parameters return RFC 9457 HTTP 400.

Agent, Runtime and Deployment detail reads use the same platform-user role as
existing collections; this is shared platform visibility, not tenant isolation.
Run lineage reads the Run's recorded immutable revision, never the current
Deployment revision. Deployment configuration is an allowlisted projection:
only integer `timeoutMs` (1–3,600,000) and `maxOutputTokens` (1–1,000,000);
unknown fields, nested values and invalid values are omitted and
`configurationRedacted` reports the omission. This view does not modify stored
execution configuration.

Runtime endpoint and Studio metadata permit HTTP(S) URLs without userinfo,
query or fragment. Unsafe legacy Studio metadata is unavailable for navigation.
Exact Session deep linking remains deferred: a supported Studio root is not a
Session deep link, and `directNavigation` remains false. Studio itself is an
optional compatibility integration and is not required for Runtime execution.

## Agent catalog and revision admission

`RuntimeAgentComposition.publicationMode` is optional: `prebuilt-only` denotes
a fixed installed/sealed Preset and permits only approved prebuilt publication;
`declarative` denotes a composition that consumes submitted definitions. Omission
retains legacy declarative behavior without inserting defaults or changing old
catalog canonical bytes/digests. Null and other values reject. Declarative Agent
and template publication against `prebuilt-only` reject even if the submitted
definition equals the approved prebuilt descriptor. Prebuilt descriptors remain
data-only `agent-data` artifacts, never executable URLs. Historical successful
command replays return their committed result without rechecking current mode.

The runtime schema also owns `RuntimeAgentCatalog`, `RevisionAdmissionBundle`,
`RevisionAdmissionReceipt` and their nested data/policy types. The management
GET catalog and PUT/GET revision paths use Platform workload identity; the Java
catalog projection uses Platform user identity. Browsers never call the Host.

PUT accepts exact canonical Agent-data bundle bytes. Catalog and request digests
use the shared Java/TypeScript canonical format, excluding only their own digest
field. Receipt identity must match the entire original bundle and pinned Host
lineage, not just the revision ID. Catalog compositions/policies sort by their
canonical identity tuples; tool names and artifact IDs sort lexicographically.
Duplicate identities reject. Every prebuilt Agent document is rehashed and
checked against the approved composition; the schema subset is not arbitrary
JSON Schema or executable plugin configuration.

First durable PUT returns 201, identical replay 200 and immutable conflict 409.
GET of a missing revision returns 404; invalid requests return 422 and unavailable
state 503. Management errors use fixed RFC 9457 Problem fields. OpenAPI records
the 4 MiB and total body-deadline/framing constraints. Transport support alone
does not establish publication persistence, admission-job fencing, READY gating
or either completed UI onboarding path.

## Immutable Agent publication

`POST /api/v1/agents/{agentId}/publications` uses Platform user identity and a
required `Idempotency-Key`. `CreateAgentPublicationRequest` selects either an
installed approved prebuilt artifact or a declarative prompt/tool/schema source
from the trusted Runtime catalog. This is data publication, not code upload.

The server stores exact canonical content and immutable Version/provenance plus
the command and audit in one PostgreSQL transaction. First success returns 201;
the same principal/key/request returns the original `AgentVersion` with 200,
even if the Host is subsequently unavailable. Reusing a key with changed content
returns 409. `PublicationProblem` describes sanitized publication/managed-guard
errors. The public request has a 4 MiB byte cap and strict UTF-8 decoding; this
Servlet endpoint does not yet impose its own total upload deadline.

Public schema validation covers structure, not operator approval or the complete
bounded Agent-data semantics. Those are independently checked by Java and Host.
Version label length also retains the existing Java/Zod 100 UTF-16-unit bound;
JSON Schema's code-point `maxLength` is a looser structural check for supplementary
characters (50 emoji fit both, 51 fail Java/Zod). Pattern validators use Unicode
matching; this does not globally change the existing string-length convention.
The publication label pattern asserts absolute end-of-input; JavaScript `$`
alone can otherwise accept a forbidden trailing newline.
Published managed data cannot use the raw registration or legacy deployment/Run
paths. A 201 publication response is not permission to execute; managed deployment
admission and the two bilingual UI flows have separate verification gates.

## Run call-chain evidence

`GET /api/v1/runs/{runId}/events` is the durable call chain for one external
deployment invocation. Payloads must stay free of secrets and full credentials.
HTTP Run create (by-id or by-key) always leaves a chain: allowed calls dispatch;
rejected calls persist a FAILED Run with `run.started` and
`invocation.authorization.denied` (matched reason `missing-credential` /
`invalid-credential` / `not-bound`) and do not dispatch. The 401/403 problem
includes `runId`. Platform merges non-secret `caller` identity into `run.started`.
The invocation key remains an address. Business tool ACLs stay in business MCP.
Production `!local` stays deny-all.

## Managed deployment admission

The Java implementation has independent offline PostgreSQL/API verification;
this is not completed browser or resident Runtime acceptance.

Managed `POST /api/v1/deployments` requires `Idempotency-Key` and exact
`configuration: {policyId, policyVersion, timeoutMs, maxOutputTokens}` from the
approved Runtime catalog. Optional sibling `mcpServers` (streamable-http remote
MCP mount values) is being added for weaver-000062 and must never be stuffed into
the exact-4 policy object. Extension slot templates are exposed at
`/api/v1/agent-versions/{id}/remote-mcp-slots`. The server creates the Deployment, immutable Revision
and installation bundle, dedicated command and pending admission job atomically.
This job is not a Run outbox event. Legacy Sample creation remains compatible.

`GET /api/v1/deployments/{id}/admission` exposes
`pending|ready|unknown|rejected`, exact resource identities, cumulative attempts
and optional sanitized reason/receipt metadata. Missing managed state is 404,
not synthetic READY. `POST /api/v1/deployments/{id}/admission/retry` requeues the
same immutable installation identity; it does not create a Version or Run.

The worker reconciles GET before PUT and validates the complete receipt before
recording READY under an unexpired fenced lease. New Run creation checks the
selected exact Revision and current operator authority in its transaction.
An identical committed Run replay returns its original identity without another
execution. READY is recorded installation evidence, not a guarantee of current
Host reachability or successful inference; dispatch still needs independent
Host validation. The worker defaults disabled until explicitly configured.
