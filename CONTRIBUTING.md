# 贡献指南

感谢你愿意为 Weaver 做贡献。

## 先读这些

| 文件 | 为什么值得先读 |
| --- | --- |
| [`README.md`](README.md) | 产品定位与仓库边界。Pi Runtime 是唯一执行面，业务 Agent 归独立的协作仓 |
| [`contracts/platform/`](contracts/platform) | 跨层合同。改合同必须同步改对应测试 |
| [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md) | 参与讨论和代码评审时的行为准则 |

## 开发环境

| 依赖 | 版本 |
| --- | --- |
| Node.js | 建议 **24.20.0**（`.node-version`）。库的 `engines` 是 `^22.19.0 \|\| >=24.0.0`，但 `packages/agent-release` 的 bootstrap 校验精确版本 `24.20.0` |
| pnpm | `9.15.4` |
| Java | 21（Maven Wrapper 自带，无需装 Maven） |
| Docker | 只有 Java 侧 `verify` 需要（Testcontainers 起 PostgreSQL） |

```bash
corepack enable
corepack prepare pnpm@9.15.4 --activate

pnpm install --frozen-lockfile
pnpm build               # typecheck 依赖各 package 的 tsc 产物，必须先 build
pnpm verify              # Node 工作区的准入包校验、lint、类型检查和测试
```

只想跑一部分时：

```bash
pnpm lint
pnpm typecheck
pnpm exec vitest run tests
pnpm test:runtime-adapter-contracts
pnpm --filter @ecochain/weaver-platform-web test tests/conversations.test.tsx
```

Java 侧：

```bash
./mvnw -f apps/platform-api/pom.xml verify        # 需要本机 Docker
./mvnw -f apps/platform-api/pom.xml -DskipTests package   # 只验编译
```

Go 侧（`runtime-operator`）：

```bash
cd runtime-operator/operator && go vet ./... && go test ./... && go build ./...
```

## 提交规范

- 使用 [Conventional Commits](https://www.conventionalcommits.org/zh-hans/)：`feat` / `fix` / `docs` /
  `refactor` / `test` / `chore`，scope 用受影响的模块名，例如 `feat(platform-api): ...`。
- 每个提交都要 DCO 签署，加 `-s` 即可：

  ```bash
  git commit -s -m "fix(runtime-operator): keep lockfile revision stable on retry"
  ```

  这表示你确认对该提交有提交权利，并同意以本仓库的 Apache-2.0 条款提供，详见
  [Developer Certificate of Origin 1.1](https://developercertificate.org/)。CI 会检查 `Signed-off-by`。

## 提交 PR

1. 大改动先开 issue 说明动机和方案，避免写完才发现方向不对。
2. 一个 PR 只做一件事。无关的重构请单独提。
3. 按 [PR 模板](.github/pull_request_template.md) 说明动机和改动范围，列出实际运行的命令和结果。有关联的 issue 请附上链接，未验证的部分请说明原因。
4. 用户可见的行为变更，在 [`CHANGELOG.md`](CHANGELOG.md) 的 `Unreleased` 下补一条。

## 测试与回归验证

请按改动类型提供验证结果。同一组测试可以覆盖多个验收条件。

| 改动类型 | 提交 PR 时需要提供的验证 |
| --- | --- |
| 修复缺陷 | 补充自动化回归测试，确认同一用例在修复前因原缺陷失败、修复后通过。再运行受影响模块的测试。 |
| 新增功能 | 列出用户可观察的验收条件，提供覆盖正常流程和关键失败路径的自动化测试。 |
| 幂等、权限、并发或任务执行 | 补充异常路径和集成测试，核对实际写入、授权结果或任务执行次数。 |
| 核心用户流程 | 提供端到端（E2E）测试，或记录可复现的人工验收步骤、预期和实际结果。注明使用了哪些真实服务和模拟组件。 |
| 接口合同（`contracts/`） | 同步更新对应的契约测试。缺少配套契约测试的合同变更不会合并。 |
| 仅修改文档 | 检查链接和示例。涉及操作步骤时，列出实际验证过的命令。 |

例如，验证消息重试时，先让服务端受理消息，再模拟响应丢失。连续重试后，检查请求体和幂等键保持一致，
并确认只创建一个 Turn、只执行一次 Run。随后主动发送相同文本，确认产生独立的新轮次。

[CI](.github/workflows/ci.yml) 会检查 Node 工作区、Agent Evals、Java API、Spring Controller MCP 示例、
Go Operator 和 DCO 签署。请在 PR 中单独记录 CI 未覆盖的验收结果。

## 评审与复审

1. **评审者提出意见。** 在相关代码行说明触发条件、实际影响和预期行为，明确区分「合并前需处理」和「非阻塞建议」。有阻塞问题时选择 **Request changes**。
2. **贡献者逐条回复。** 将修改推送到原 PR 分支，新增提交也要用 `git commit -s` 签署。在每条需要处理的行内评论下说明改动，附上提交链接和验证结果。有不同意见时，请在原讨论中说明理由或替代方案。
3. **贡献者请求复审。** 逐条回复后，请原评审者复审。可以另发一条总评论汇总进展。
4. **原评审者确认解决。** 检查最新改动，按风险独立复验关键场景。确认问题已解决后，点击 **Resolve conversation**。双方同意留待后续处理的建议，可在原讨论中关联跟进的 issue 后结束讨论。
5. **评审者批准，维护者合并。** 标记解决只结束当前讨论。所有阻塞问题解决后，评审者对整个 PR 提交 **Approve**。维护者确认最新提交已通过必需的 CI 检查后再合并。

以会话重试为例，一条便于复审的行内回复可以这样写。

> 已在 [6d84e63](https://github.com/CoooderSan/weaver/commit/6d84e632a87f2f6778f0a9bc685c36c543bfc79e) 修复并补充回归测试。
> 测试模拟首次创建会话超时、重试返回 401，再次点击创建按钮后，确认三次请求的请求体和幂等键都相同。

## 不要提交

- 内网主机名、内网 IP、私有镜像仓库地址、内部文档链接
- 任何凭据：token、AK/SK、kubeconfig、私钥
- 真实业务数据、生产日志、客户信息

测试里需要外部地址时用 `example.com` / `example.invalid` 之类的保留域名。

## 协议

- 仓库代码以 [Apache-2.0](LICENSE) 授权，版权声明见 [`NOTICE`](NOTICE)。
- 你提交的贡献按同一协议（inbound = outbound）授权，不需要另签 CLA。
- 安全漏洞**不要**开公开 issue，走 [`SECURITY.md`](SECURITY.md) 的私密渠道。
