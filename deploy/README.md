# Optional Kubernetes

Weaver does not require Kubernetes. A laptop can run the control plane, PostgreSQL, and one Pi
host with `scripts/local-dev.mjs`. Use this directory when you already operate a cluster (kubeadm,
k3s, or kind) and want a replica pool.

There are no Weaver CRDs. The official disposable Kubernetes smoke uses kind 1.33.1; the product
does not pin a k3s version.

[简体中文](README.zh-CN.md)

## What this tree contains

| Path | Role |
| --- | --- |
| [`pi-durable-host/`](pi-durable-host/) | Host Deployment, Service, HPA, PDB, NetworkPolicy, pool-reclaim RBAC |
| [`platform-web.yaml`](platform-web.yaml) | Sample console Deployment |
| [`../runtime-operator/docs/`](../runtime-operator/docs/) | Lockfile operator, Flyway notes, optional protected rollout |

Platform API, PostgreSQL, and the operator Deployment are not fully specified here. Provide those
with the same namespace, a PostgreSQL 16 volume, and Flyway through the version shipped on the API
image (V46 on current `main`).

## Minimum declarative path

This is the default Host image (`tools/pi-durable-host-admission/container/Dockerfile`) and
composition `pi-durable-standard`. Independent artifacts stay off.

| Piece | Constraint |
| --- | --- |
| Nodes | linux/amd64 if you build or pull amd64 images; at least two schedulable nodes if you want a replica on each node |
| PostgreSQL 16 | Persistent volume. API database and Host journal both live here. Host `/data` is emptyDir only |
| Host replicas | Two. HPA `minReplicas` 2, PDB `minAvailable` 1, RollingUpdate `maxUnavailable: 0` |
| Bind | `WEAVER_BIND_HOST=0.0.0.0` |
| Catalog | `WEAVER_RUNTIME_RELEASE_DIGEST` must be `sha256:` plus 64 lowercase hex matching the running Host image. Without it the catalog has no compositions |
| Secrets | Platform and Host tokens, model key. Never in manifests or `VITE_*` |
| Probes | Host `/health` readiness. `terminationGracePeriodSeconds` must exceed the Host drain window (the sample uses 30s) |

Apply order for the Host pool is in [`pi-durable-host/README.md`](pi-durable-host/README.md). Keep
`weaver.platform.pool.reclaim.enabled` off until conversations exist; an empty database is eligible
to drain immediately.

Publish agents through `POST /api/v1/agents/{id}/publications`. Direct `POST .../versions` returns
`409 managed-publication-required`.

## HTTP consoles

The sample Service is ClusterIP. If you expose the console on plain HTTP (NodePort or an HTTP
Ingress), the browser is not a secure context and `crypto.randomUUID` is missing. Serve HTTPS, or
inject a polyfill in the console web server. Do not put internal hostnames in Git.

## Conversation routing

The platform pins a conversation to the replica that first accepted it while that replica stays
Ready. The next turn of a new conversation can land on another replica. Cross-replica resume of the
same conversation is when the sticky target is NotReady. The Service has no session affinity.

Manual `kubectl delete pod` and HPA scale-down are not covered by [protected rollout](../runtime-operator/docs/protected-rollout.md).

## Turn on later

| Capability | Extra cluster pieces | When |
| --- | --- | --- |
| Shared-image lock merge | `runtime-operator` plus builder Jobs and a registry the Jobs can push | You still merge per-agent lockfiles into one Host image |
| Independent artifacts | Host image from `Dockerfile.artifacts` (Node 24.20.0), identical approvals and cache on every replica, blob store | Opt in per [independent-agent-release.md](../docs/independent-agent-release.md). Old probe Hosts reject `agent.codeArtifactDigest` |
| Idle scale-to-zero | Platform ServiceAccount `weaver-platform-pool-reclaim`, `pool.kubernetes.enabled=true` | Warm pool first. Reclaim deletes or rebuilds the PDB |
| Protected Host rollout | Extra RBAC, drain token, lane labels on Deployment and Service | Operator-initiated image updates only |
| Mid-run takeover / callback replay | Shared journal plus two Hosts; cluster proof is a real Pod kill during a Run | Open [#54](https://github.com/CoooderSan/weaver/issues/54) and [#55](https://github.com/CoooderSan/weaver/issues/55). Protocol labs also run as local processes |

[#54](https://github.com/CoooderSan/weaver/issues/54) takes over the original Run when a replica dies
mid-turn and rejects stale writes. [#55](https://github.com/CoooderSan/weaver/issues/55) keeps the
original result and replays the callback. Neither is in the current manifests. #54's acceptance asks
for both local-process and real Pod evidence.

## Related

- Local Hello World: `scripts/local-dev.mjs`
- Kind-only Host restart smoke: `tools/pi-durable-host-admission/smoke-kubernetes-turns.mjs` (disposable cluster, do not point it at a shared namespace)
