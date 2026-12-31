# Local decision support in the control plane

Decision records describe a caller's choice and its evidence. They can reference several calculations, including results produced outside Weaver, or no computation at all. An optional Agent Run ID only provides provenance. Reading a record never starts a Run.

## Access and storage

Use the existing platform user boundary. The operator binds one authorized business system to the deployment with `weaver.dsp.business-system-id`. There is no default system and callers cannot set one in request data. This initial binding fits a single system per deployment. Do not use it for a multi-system installation without an authorized scope resolver. Existing Runtime and Invoker roles do not gain access to these endpoints. This change does not introduce a production identity provider or modify the non-local security profile.

The Flyway migration `V42__decision_records.sql` adds the record, event and candidate tables to the platform's PostgreSQL database. Each composite index allows up to 2500 UTF-8 bytes across its text columns (system + record, plus event key, event key + candidate ID, or calculation ID + model version). Create leaves two UTF-8 bytes for a one-byte event key and a one-byte candidate ID so a new record can still accept an append. Record IDs omit U+2028 and U+2029, which Spring Security's default firewall rejects in decoded paths. Larger keys return HTTP 400. An append locks only the corresponding header. A repeat of the same event key and content returns `appended: false`. Reusing the key with different content returns HTTP 409. Store observed values and corrections as distinct events. Text originals preserve whitespace. Digest-only sources require independent retrieval and verification before replay.

## HTTP

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/api/v1/decision-records` | Create a record with an ID and the actual input text |
| POST | `/api/v1/decision-records/{recordId}/events` | Append a report, choice, observed result, correction or supporting evidence |
| GET | `/api/v1/decision-records/{recordId}` | Retrieve the full record in append order |
| GET | `/api/v1/decision-records` | Match all supplied filters on a single candidate and return matching records |
| GET | `/api/v1/decision-records/index/entries` | Page through scoped record IDs and event counts, including records without candidates |

See [OpenAPI](openapi.yaml) and the [decision schema](schemas/decision-records.schema.json). The candidate lookup consumes `calculationId`, `candidateId`, `modelVersion`, `recommended` and `adopted`. Each is optional and single-valued. This search returns complete records with matching candidates. It does not paginate. A record with no calculation remains accessible by ID and through the index.

The first selection omits `supersedesSelectionId`. Subsequent revisions refer to the previous selection's event key. A single complete chain determines the effective selection. Disconnected or conflicting revisions remain available for review and yield `CONFLICT`. A filter on `adopted`, including false, excludes unresolved records. Supersession does not transfer approval, observed values or execution rights. A correction remains attached to its referenced event.

### Record index

The REST index uses the same list permission and business system scope as the candidate search. It includes empty records and records with only supporting evidence. The response contains `items` and `hasMore`. Each item has only `id`, `eventCount`, `reportCount`, `adoptionCount`, `actualCount`, `correctionCount` and `evidenceCount`. Counts cover all stored events, including prior choices and corrections. A report counts once regardless of candidate count. The index skips inputs, event content and candidate data.

All three query parameters are optional and single-valued. A body, duplicate or unknown parameter returns HTTP 400.

- `limit` defaults to `20`. Supply ASCII decimal digits for 1 through 100, without a sign, padding or leading zeros.
- `evidenceKey` selects records containing an event of kind `evidence` with that exact nonblank key. Whitespace and case are preserved. The filter does not restrict the counts.
- When `hasMore` is true, set `after` to the last item's unmodified ID, URL-encoded as a query value, and retain the same filter. IDs are ordered by PostgreSQL `COLLATE "C"` ascending. The lower bound is exclusive.

Each request reads a fresh snapshot. Records added before the cursor can be missed and counts may change between pages. The single-segment IDs `index` and `entries` remain available for normal record reads.
