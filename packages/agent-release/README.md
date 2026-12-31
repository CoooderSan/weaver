# Weaver Agent Release SDK

Weaver 发布的 canonical Agent 文档、schema 校验、安装闭包和受信启动基础库。Agent 仓库通过版本化 npm package 使用这些协议，不应复制 schema，也不应引用 Weaver 源码路径。

这个包不会自行安装依赖、访问制品 URI、调用模型或工具，也不会修改运行中的 Runtime。`bootstrap/host.mjs` 是由平台运维方控制的固定启动入口，只会在完整快照校验通过后导入快照中的固定 `host.mjs`。

## 预览制品升级

`weaver-node-v1` 的清单现在将 `compatibility.harnessVersion` 纳入摘要。用新版 SDK 重新打包缺少该字段的预览制品，审批新摘要，再发布引用新摘要的 Agent 版本。先在新副本验证冷启动和缓存命中，保留旧副本直至旧工作结束。仅修改外层描述符无法升级制品。纯声明式 Agent 无需重新打包。

## 安装

正式消费者必须固定精确版本，不能使用 `workspace:`、`file:`、`link:` 或 sibling 仓库路径。包发布在 npmjs 公开源：

```sh
pnpm add --save-exact @ecochain/weaver-agent-release@0.1.0
```

如果本机曾经把 `@ecochain` 指到阿里云制品库，先执行 `npm config delete @ecochain:registry`，否则会装到私有仓库。

发布认证只能配置在 CI 或用户级 `.npmrc` 中，不能写入仓库。发布时应指定只指向 `https://registry.npmjs.org/` 的独立 user config，避免本机已有的 `@ecochain` scoped Registry 覆盖目标地址。token 值不得进入 README、仓库 `.npmrc`、shell 历史或 Git diff：

```sh
pnpm --dir packages/agent-release build
pnpm --dir packages/agent-release test
pnpm --dir packages/agent-release typecheck
pnpm --dir packages/agent-release lint
(cd packages/agent-release && npm pack --dry-run)
(cd packages/agent-release && npm publish --userconfig /path/to/npmjs-only.npmrc --access public --ignore-scripts)
```

`npmjs-only.npmrc` 是不入库的临时或用户级配置。发布前必须确认版本未被占用，并检查 dry-run 包内容只包含 `lib/**`、`bootstrap/**`、`package.json` 和 README；发布日志中的目标地址必须是 `https://registry.npmjs.org/`。发布后的干净消费者应从 npmjs 安装精确版本，再验证包根 API 和 bootstrap subpath 均可解析。

## Public API

```ts
import {
  createManifest, manifestDigest, materializeSnapshot, createTrustedCatalog,
  canonicalAgentDocument, agentDocumentDigest, verifyAgentDocument,
  assertBootstrapEnvironment, prepareInstalledClosure,
} from '@ecochain/weaver-agent-release';

const bootstrapUrl = import.meta.resolve(
  '@ecochain/weaver-agent-release/bootstrap/host.mjs',
);

// Operator preparation, not a browser/API request. All dependencies already expanded.
const manifest = await createManifest('/trusted/staging/release', {
  schemaVersion: 1,
  compositionId: 'platform-fixture/v1',
  requiredCapabilities: ['fixture.read/v1'],
  compatibility: {
    nodeVersions: [process.versions.node],
    platforms: [`${process.platform}-${process.arch}`],
    nodeModuleAbi: process.versions.modules,
  },
});
const expectedDigest = manifestDigest(manifest);
const policy = {
  compositions: ['platform-fixture/v1'],
  capabilities: ['fixture.read/v1'],
};
await materializeSnapshot('/trusted/staging/release', '/trusted/releases/release-1',
  manifest, expectedDigest, policy);

// Persist this approved expected digest independently in operator-controlled configuration.
const catalog = createTrustedCatalog([{
  releaseId: 'release-1', snapshotRoot: '/trusted/releases/release-1',
  manifestDigest: expectedDigest, compositionId: 'metrics-report/v1',
}]);
assertBootstrapEnvironment(); // fixed trusted bootstrap must do this BEFORE release imports
await catalog.verify('release-1', policy); // rehash every listed byte, every admission
```

- `createManifest(sourceRoot, metadata)`: inventories **every** regular file, including package manifests, lockfiles, implementation, dependencies, native libraries/helpers and other assets present in staging. Does not infer missing dependencies from imports or lockfiles.
- `materializeSnapshot(sourceRoot, newDestinationRoot, manifest, expectedDigest, policy)`: checks the source inventory against independent approved identity, physically copies files exclusively, hashes copies, checks the source again and verifies the result. Source modifications cannot mutate the copied snapshot. Destination must not exist; parents must exist. Failures never overwrite or automatically delete an installation; retain incomplete files as non-approved evidence.
- `verifySnapshot(root, expectedDigest, policy)`: requires canonical on-disk manifest and exact inventory (no extras/missing files, even empty directories), hashes all files, validates composition/capabilities and exact Node version/platform/architecture/module ABI. Returns normalized manifest, not an executable capability.
- `createTrustedCatalog(entries)`: snapshots operator entries, refuses duplicates and unknown releases; immutable public digest excludes machine paths. Caller must authenticate/own the catalog source. A digest supplied in an artifact's own metadata is **not** authority. Changing caller objects after construction cannot replace approved hashes.
- `canonicalAgentDocument`, `agentDocumentDigest`, `verifyAgentDocument`: separate data identity referencing exact runtime code digest/composition. Multiple prompts/tools/schema versions coexist without new code loading. Expected data digest and approved tool subset come from the publication/admission bridge, not the document itself.
- `assertBootstrapEnvironment`: rejects `NODE_PATH`, `NODE_OPTIONS`, preload/loader/import/eval/conditions flags. It cannot undo a hook already executed by Node; operator must also sanitize the launch environment before Node starts. Do not execute untrusted hooks and then call this function as a security boundary.
- `prepareInstalledClosure(options, newDestination)`: 通过包根公开的运维侧闭包准备 API；只读取已安装依赖图并复制到新的 staging 目录，不执行安装脚本。
- `@ecochain/weaver-agent-release/bootstrap/host.mjs`: 固定 bootstrap 的 package subpath。消费者应通过 package resolution 获取它，不能拼接 Weaver 仓库路径。

Methods reject with stable `ReleaseError.code` for validation failures. Filesystem/I/O failures also reject; the future HTTP Host must sanitize all errors rather than return raw OS error strings/paths.

## Canonical format (Java interoperability)

Manifest v1 UTF-8 serialization is no-whitespace JSON, fields in this exact order:

```text
schemaVersion, compositionId, requiredCapabilities,
compatibility { nodeVersions, platforms, nodeModuleAbi },
files [ { path, size, sha256, executable } ]
```

Lists of capabilities, Node versions and platforms are unique and lexically sorted; files sorted by path. `sha256` values include the `sha256:` prefix and lowercase hex. `executable` is a required boolean included in the digest: native helper execute permission must not disappear during installation. Copied files become 0444 or 0555; directories 0555; no write/setuid/setgid bits are propagated. On-disk manifest is exactly `weaver-release.json`, excluded from its own inventory. File sizes are nonnegative safe integers (no negative zero). Unknown fields and schema versions reject.

Agent data and public catalog projections use `canonicalData`: recursively **UTF-16 code-unit sorted** object keys (Java `String.compareTo`), array order preserved, no whitespace, UTF-8 without BOM. Strings use ECMAScript JSON escaping: quote/backslash escaped, `\b\t\n\f\r` short escapes, other U+0000–001F as lowercase `\u00xx`; slash and non-ASCII characters stay literal. No Unicode normalization. Lone surrogates reject. Numbers must be integers in `[-9007199254740991, 9007199254740991]`, no -0/fraction/exponent output; decimal quantity values belong in strings. This is a restricted custom format, **not a claim of RFC 8785 JCS support**. Parsed wire text must equal reserialized canonical bytes; duplicate keys, whitespace, alternate escapes and numeric spellings reject.

Golden interoperability vectors: `test/canonical-golden.json`. Node and Java's `WeaverCanonicalJsonTest` consume the same checked-in vectors, including semantic integer normalization and keys longer than Jackson's default name limit. Typed integer-valued floating/decimal nodes normalize to integers; strict canonical wire input still rejects `1.0`, `1e0` and `-0`. Java checks compact BigDecimal range/fraction before exponent expansion. This helper is not yet wired into publication/admission API persistence. Do not recompute digests by reserializing PostgreSQL JSONB.

Agent data exact keys: `schemaVersion:1`, `kind:'agent-data'`, `runtimeReleaseDigest`, `compositionId`, `prompt`, `tools`, `inputSchema`, `outputSchema`. Tool IDs are normalized unique/sorted; prompt nonempty, max 64,000 UTF-16 units. Schema subset: `type` object/array/string/integer/boolean/null; `properties`, `required`, `additionalProperties:false`, `items`, scalar `enum`. No number type, `$ref`, defaults, custom keywords, raw host/framework configuration, module path, provider endpoint or credential field. Object schemas must specify properties/required/additionalProperties.

`createAgentValueValidation(canonicalText, expectedDigest, approval)` verifies the exact Agent document and retains private detached schemas. Its `input(value)` / `output(value)` enforce this subset with canonical byte/depth/node bounds, returning detached JSON without coercion, defaults or stripping extra fields. Schema mismatch uses controlled `agent-input-schema-mismatch` / `agent-output-schema-mismatch`; canonical-bound errors remain their original controlled codes, never echoing values. Host still must **call these gates** before execution and success publication and enforce composition-specific report evidence; this library alone does not prove the UI configuration reaches the runtime.

## Operator-owned bootstrap (offline foundation)

`bootstrap/host.mjs` must remain outside the release's control. Its positional
arguments are an absolute snapshot root, an independently approved manifest digest,
and JSON policy with exactly `compositions` and `capabilities` string arrays.
It verifies the complete snapshot before importing the fixed `host.mjs` inside it;
the caller cannot supply another entrypoint. This initial bootstrap pins **Node
24.20.0**, independently of the wider library engine range.

The launcher must sanitize Node options/preloads **before process startup** and set:

```text
NARB_DISABLE_NATIVE_CACHE=1
NARB_DISABLE_LOCAL_BUILD=1
NARB_BACKEND=napi
```

Conflicting or additional `NARB_*` overrides reject. These use the installed native
loader's upstream options; they do not prove actual native execution compatibility.
Synchronous Node resolve/load hooks permit builtins and canonical manifest-listed
snapshot files only, checking parent, file identity, links, mode, size and bytes.
Percent/backslash/query aliases are rejected before Node canonicalization; package
local `#imports` remains supported. Controlled rejection codes never include raw paths.

When the approved inventory contains `closure.json`, the bootstrap validates its
canonical instance graph and routes imports through `lib/closure-routing.js`.
The outer inventory/hash checks remain mandatory on parent, result and load.
Only the fixed Host maps to root-package edges; arbitrary root files do not.
Snapshots without a graph retain the inventory-only synthetic fixture path;
that path is not permission to admit managed releases without a graph.

Child-process fixtures exercise ESM/CJS, exports conditions, JSON, package imports,
external traps, tampering and exact graph routing for sealed fixtures.
The Host's `sealed-static-composition.test.mjs` additionally executes an official
model → tool → model loop from copied snapshot modules, with exact approved
prompt/schema/tool binding and staging-mutation isolation. The operator-owned
bootstrap/verifier stays outside that snapshot. This narrow static composition
does not activate Loader/Presets or native binaries; **those compatibility paths,
resident Host admission and combined sealed durable execution remain unverified**.
This is not a sandbox: admitted code, builtins, FFI, system libraries, arbitrary
filesystem reads and child binaries require the separately stated operator trust.

## Bounds and trust limitations

### Installed dependency staging

`lib/closure.js` exposes operator-only `scanInstalledClosure(options)` and
`prepareInstalledClosure(options, newDestination)`. Options select `sourceRoot`,
`rootPackage`, `lockfile` and explicit `workspacePackages[{directory, include}]`.
Each workspace selection must contain `package.json` plus reviewed build/assets;
source trees, tests, state and credentials are not implicit release inputs.

The scan preserves real installed instance identities (including equal-version
peer contexts), exact dependency/optional/peer bindings, cycles and missing
optional decisions. A deterministic default instance per package name lives at
`node_modules/<name>`; additional instances live under
`instances/<id>/node_modules/<name>`. `closure.json` contains paths/identities,
bindings, Node/platform and lockfile digest, but no source absolute paths.
Preparation copies all allowed installed package file bytes, expands internal
content links and breaks hardlinks. Empty directories are omitted; exact source
directory topology is not preserved. Escaping links, unselected workspace content, missing
required dependencies, conflicting paths and overlapping/existing destinations
reject. All source content is inventoried before destination creation; write-time
failure leaves partial staging for inspection, never automatic approval.

This is **staging, not a resolver or release approval**. Plain
Node resolution over this layout does not preserve every recorded dependency
edge. The separate router enforces exact fixture bindings; reviewed official runtime
dynamic edges and actual native snapshot execution still require acceptance.
Apply manifest/materialization verification only after the fixed Host and all
approved assets are present; no install scripts or imported package code run
during scan/copy. A lockfile digest records evidence, not semver solving or proof
that the installed tree matches a clean lockfile installation.

### Exact instance routing

`lib/closure-routing.js` exposes
`createClosureRouting(snapshotRoot, canonicalClosureText, options?)`, returning
frozen `{ resolve, ownerOf }` without installing hooks or evaluating package code.
Use only with an independently verified, operator-owned, quiescent snapshot and
outer resolve/load integrity checks. Declared edges and self references select
exact instances; missing optional edges cannot fall through to installed defaults.
Relative/absolute private imports cannot cross package owners even if both files
are listed. Node retains exports, subpath and import/require condition semantics.

On tested Node 24.20.0, CJS default resolution ignores a changed hook parent;
the router delegates through `createRequire` at the real, listed target
`package.json`, with an exact synchronous reentry frame and target-owner check.
No invented parent is exempted from integrity checks. Package-local conditional,
pattern and builtin `#imports` work; external-package mappings fail closed with
`closure-imports-external-unroutable`, rather than guessing a hoisted target.

The library's optional `reviewedBindings[{from,name,to,reason}]` accepts only exact
operator-code grants, never replacements for declared/missing edges. The current
bootstrap supplies none and exposes no browser/graph-controlled grant mechanism.
Fixture routing checks do not establish actual official dynamic bindings.
Ownership follows Node's parent URL; admitted trusted code can deliberately
construct `createRequire` at another listed package.json. Ordinary cross-owner
import rejection is not a malicious-code package isolation guarantee.

### Snapshot boundary

- Value traversal accepts ordinary JSON objects and standard-prototype arrays, reads checked own data descriptors, and never invokes caller-provided array methods or accessors. This is not a JavaScript Proxy sandbox: reflection can execute Proxy traps; do not accept arbitrary in-process executable objects as an untrusted wire boundary.
- Canonical data documents max 4 MiB. Release manifests use a separate 16 MiB limit because their per-file integrity records grow with the approved closure; manifest generation, serialization, digesting, materialization and cold verification all enforce that same limit. Generic JSON depth remains 32 / 100,000 nodes; schema depth 16; 50,000 files, each max 128 MiB, total max 2 GiB; traversal max 100,000 entries. Node version and module ABI are exact allowlists, not semver ranges. Native OS/libc/runtime compatibility beyond those declared values still needs deployment testing.
- Canonical relative POSIX paths only, ASCII segments, max 1024 characters / 64 segments. No `..`, empty segments, backslashes, encoded paths, Windows device names, duplicate/case-folded file identities, file-directory prefix conflicts or manifest self-entry. Conservative filename restrictions can reject otherwise valid npm packages; operator must resolve this explicitly, not silently omit assets.
- Manifest source and snapshot reject **all symlinks and multi-link regular files**, including internal pnpm links and hardlinks. The separate staging helper physically expands reviewed installed content before these APIs. Do not point manifest/materialization directly at a pnpm workspace or claim lockfile-only hashing validates executed dependencies.
- The bootstrap has a fixed path-based entry; there is no artifact URI loader. Exact routing and a copied official static execution fixture are tested, but production Host composition factories and their complete lifecycle still need integration. Arbitrary dynamic imports/child binaries/data loads are not statically proved by a file manifest.
- Caller must exclusively own trusted staging/install roots and keep snapshots under operator-controlled read-only ownership. lstat/O_NOFOLLOW, file-descriptor identity checks and repeated manifest/inventory hashing detect observed changes, but Node path APIs are not an openat-based hostile concurrent-filesystem sandbox. The owning OS administrator or arbitrary admitted code can defeat same-user chmod. No promise against malicious parent-directory replacement or post-verification writes.
- Copy uses exclusive creation, per-file fsync and manifest-last completion, but this is **not a crash-atomic durable publication protocol**: parent-directory fsync, atomic admission records, owner lock, lineage and idempotent HTTP receipts belong to the future Host bridge. Partial directories are never automatically treated as approved; each admission must reverify before any execution.
- Browser never installs code. Approval/catalog provisioning and dependency packaging are operator actions; immutable Agent data publication is a separate bounded bridge. This foundation does not complete either UI creation workflow or user manual acceptance.

## Offline verification

```sh
pnpm --dir packages/agent-release test
pnpm --dir packages/agent-release typecheck
pnpm --dir packages/agent-release lint
```

The test script builds **only this new package**, then uses temporary filesystem and child-process fixtures; no Live Sample/Ops service, credentials, network, model, real business data or database is involved. Native binary test bytes are inert fixture data, not evidence of native execution compatibility. Existing root tools supply TypeScript/ESLint at development time; package-local Node type declarations support checking the bootstrap hooks. This package adds no runtime dependencies.

## 独立扩展制品（weaver-node-v1）

构建者用原工程锁文件执行冻结安装和编译。SDK 只读取指定的产物和已安装生产依赖，生成可供外部仓库保存的对象。仅适用于受信项目。工具实现通过默认导出的工厂接收宿主提供的 `defineTool` 和 `defineExtension`，参考 [示例 A](examples/agent-a/index.mjs)。不需要在扩展中再安装 Pi。

从仓库根目录运行以下命令。使用与目标 Host 一致的 Node 24.20.0、平台和原生 ABI，并预置 pnpm 9.15.4。两份示例使用同名依赖的不同版本。

```sh
pnpm --dir packages/agent-release build
for agent in agent-a agent-b; do
  project="packages/agent-release/examples/$agent"
  (cd "$project" && pnpm --ignore-workspace install --frozen-lockfile --ignore-scripts)
  node packages/agent-release/bin/pack.mjs "$project" index.mjs demo-composition ./target/objects
done
```

- 通过构建环境的 npm 配置指定公共代理和私有 scope，仅在安装时挂载凭据。隔离网络中可先在同平台预热 pnpm store，再执行上述 install 并加 `--offline`。缓存缺失时安装应失败，不发布候选。示例无需安装脚本；原生模块还需单独准备已审核的工具链与平台二进制。不要将凭据、带签名的 URL 或私有配置写入包、锁文件或清单。
- 发布包的 CLI 为 `weaver-pack <工程目录> <相对入口> <compositionId> <输出目录> [附加文件或目录...]`。默认包含 package.json 和入口。多文件项目要显式包含编译目录等运行资源。CLI 处理独立 pnpm 工程，工作区工程用 `packCodeArtifact` 指定所有 workspacePackages。打包依赖图包括生产依赖、可选依赖和 peer 实例，排除仅开发依赖。SDK 不替 CI 验证锁文件与安装目录一致性。
- 标准输出是一份可传给 `publishProviderNeutralAgent({ ...definition, codeArtifact })` 的描述。文件名为去掉 `sha256:` 的对象摘要加 `.json`。CI 将该文件按原名上传到既有只读分发源，上传后逐字节核验。不得改写 JSON。相同产物重试只复用内容对应的文件，不覆盖冲突。构建失败重试、授权和制品保留由外部 CI 与仓库管理。
- `codeArtifact.digest` 绑定整个传输对象，`manifestDigest` 绑定内部清单。对象只含 manifest 与按路径索引的 Base64 文件，传输上限 128 MiB。SDK 为根包写入统一的 host.mjs 导出入口。Host 从独立审批记录取得批准的对象摘要，使用 `unpackCodeArtifact(bytes, newPath, codeArtifact, policy)` 校验并在专属新目录物化只读快照，网络地址与签名不进入 Agent 文档。实际加载前仍需核实 Harness 版本和运行策略，启用 `createClosureRouting`，按声明的工具范围注册扩展。本流程不提供任意代码沙箱。
