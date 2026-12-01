# 贡献指南

感谢你愿意为 Weaver 做贡献。

## 先读这些

| 文件 | 为什么值得先读 |
| --- | --- |
| [`README.md`](README.md) | 产品定位与仓库边界。Pi Runtime 是唯一执行面，业务 Agent 归独立的协作仓 |
| [`contracts/platform/`](contracts/platform) | 跨层合同。改合同必须同步改对应测试 |
| [`docs/adr/`](docs/adr) | 已接受的架构决策，避免重复讨论已经拍过的问题 |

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
pnpm verify              # 完整门禁：pi-durable 准入包校验 + lint + typecheck + 全部测试
```

只想跑一部分时：

```bash
pnpm lint
pnpm typecheck
pnpm exec vitest run tests
pnpm test:runtime-adapter-contracts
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
2. 一个 PR 只做一件事；顺手重构请单独提。
3. PR 描述里写清动机、改动范围和验证方式，贴出实际跑过的命令与结果。
4. 用户可见的行为变更，在 [`CHANGELOG.md`](CHANGELOG.md) 的 `Unreleased` 下补一条。
5. 变更涉及合同（`contracts/`）时，同时更新对应的契约测试；只改实现不改合同测试的 PR 不会合并。

CI 会跑：Node（lint / typecheck / `pnpm verify`）、Java `verify`、Go vet+test+build，以及 PR 的 DCO 签署检查。

## 不要提交

- 内网主机名、内网 IP、私有镜像仓库地址、内部文档链接
- 任何凭据：token、AK/SK、kubeconfig、私钥
- 真实业务数据、生产日志、客户信息

测试里需要外部地址时用 `example.com` / `example.invalid` 之类的保留域名。

## 协议

- 仓库代码以 [Apache-2.0](LICENSE) 授权，版权声明见 [`NOTICE`](NOTICE)。
- 你提交的贡献按同一协议（inbound = outbound）授权，不需要另签 CLA。
- 安全漏洞**不要**开公开 issue，走 [`SECURITY.md`](SECURITY.md) 的私密渠道。
