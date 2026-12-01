# weaver-runtime-operator

Weaver 执行面依赖交付：接 lock、打镜像、滚动 Runtime Deployment。

**Weaver 出 lock；builder 出镜像；operator 滚动。** 本目录在 Weaver 仓库内，Weaver 进程仍不跑 install。

| 组件 | 职责 |
|------|------|
| Weaver | 注册校验、合并 lock、events / latest / builds、赋 `lockVersion` |
| **operator** | 轮询 events、按 `stateDigest` 拉起 builder、钉/滚动 Deployment |
| **builder** | 一次性 Job：拉 latest、frozen install、打镜像、push、向 Weaver `/builds` 回报 |

`weaver-runtime-builder` 不是独立项目，和 operator 同一仓库，产物是独立的 Job 镜像。

整体架构见 [docs/architecture.md](docs/architecture.md)。

## 流程

1. Agent 注册 → Weaver 校验（exact pin、同 Version 不可变）。通过后只更新当前 lock 状态，算出 `stateDigest`，**不发 lockfile 快照，Weaver 不跑 install**。
2. operator 轮询 `GET /internal/v1/lockfiles/events`；`lock.changed` 起 Job。
3. operator 按 `stateDigest` 起 Job；同 digest 只构建一次；连续注册合成一次构建。
4. builder 拉 `GET /internal/v1/lockfiles/latest`，frozen install，打运行时镜像（只含运行时 + 依赖，不含 smoke、不含 lockfile），push，`POST /internal/v1/lockfiles/builds`（成功 `ready`，失败 `failed`+`failureCode`，不带 `lockVersion`）。
5. install / build / push 失败 → `BUILD_FAILED` / `PUSH_FAILED`，Weaver 不赋 `lockVersion`，线上继续旧镜像。
6. Weaver 赋版本后发 `lock.updated`，operator 钉 `imageRef`。构建期间又有注册：回传对比 `stateDigest`，不一致再补一次。
7. 一个镜像名，`latest@sha256` 指向新层。无 Deployment 则创建；有则 maxSurge 起新 Pod。旧 Pod 有会话不杀、无会话退出；drain 30min 超时 `DRAIN_TIMEOUT`，保留旧 Pod。
8. HPA 扩出来的 Pod 拉当前 `latest@sha256`，进来 Ready，不再安装。
9. 历史 digest 保留 3 个，无引用再 GC。回滚靠重发旧 `lockVersion`。

接口字段见 [docs/contract.md](docs/contract.md)。鉴权用独立 service token，不用用户凭据。

## 目录

```
runtime-operator/   本目录（Weaver 仓内）
  operator/         controller-runtime Manager + 轮询 lockfile events（Go，对齐 jobpilot）
  builder/          一次性 Job 镜像：install + BuildKit（rootless daemonless）build + push
  deploy/           部署到 weaver 命名空间的清单
  docs/             架构与 Weaver 契约
```

镜像从本目录构建：

```bash
docker build -f operator/Dockerfile --build-arg GOPROXY=https://goproxy.cn,direct .
docker build -f builder/Dockerfile --build-arg GOPROXY=https://goproxy.cn,direct .
```

## 现状

operator 轮询 Weaver events 起 Job，`lock.updated` / `POST /build-report` 钉镜像。builder 拉 latest、BuildKit 打包、回报 `/builds`。drain 未做。
