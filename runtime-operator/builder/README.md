# builder

一次性 Job 镜像 `weaver-runtime-builder`。operator 按 digest 拉起，跑完退出，不常驻。整体见 [docs/architecture.md](../docs/architecture.md)。

Go 程序（`operator/cmd/builder`）跑在 `moby/buildkit:v0.34.2-rootless` 上：拉 `GET /internal/v1/lockfiles/latest` → 写 Dockerfile → `buildctl-daemonless.sh` 打运行时镜像并 push → `POST /internal/v1/lockfiles/builds`（`ready` / `failed`，不带 `lockVersion`）。不用 kaniko。digest 与 Job 不一致则跳过（已被更新的 lock 合成）。

基础镜像 `RUNTIME_BASE_IMAGE` 需要提供 `node` 用户和组、运行时代码和 `package.json`（默认工作目录 `/app`）。pnpm 用镜像里的 corepack，不写 `/usr/bin`。生成的 Dockerfile 把 `package.json` 副本放入可写的 `/tmp/weaver-install`，用 `node` 用户执行 frozen install 和依赖脚本。最终阶段用 root 清理旧 `node_modules`，只复制新依赖并切回 `USER node`，保留基础镜像的原始清单。install 打开 `dangerouslyAllowAllBuilds`，并关掉 `minimumReleaseAge`。不拉 `docker.io/docker/dockerfile`。国内集群设 `NPM_REGISTRY=https://registry.npmmirror.com`。基础镜像已有的 dependencies 必须与 lock 根 importer 的对应 specifier 一致。Builder 从根 importer 生成 weaver-dependencies.json，并仅在安装阶段补入新增依赖及别名。缺失或改写平台依赖会中止构建。

```bash
docker build -f builder/Dockerfile --build-arg GOPROXY=https://goproxy.cn,direct .
```

operator 给 Job 的 rootless 条件：uid 1000、`BUILDKITD_FLAGS=--oci-worker-no-process-sandbox`、seccomp/AppArmor Unconfined、emptyDir 挂 BuildKit 状态盘。集群不允许 Unconfined 时构建起不来。

缓存现在是 Job 内 emptyDir，冷启动。跨 Job 复用以后给 `/home/user/.local/share/buildkit` 换 PVC，或 `--export-cache`。registry 凭据走 `REGISTRY_USER` / `REGISTRY_PASSWORD`（仍是 env，以后改 Secret）。

非 root 构建回归测试使用本地 `node:24.20.0-bookworm-slim` 镜像和 Corepack 的 pnpm 9.15.4 缓存。构建步骤和测试容器均禁用网络。在 `runtime-operator/operator` 目录运行

```bash
WEAVER_TEST_COREPACK_PNPM="$HOME/.cache/node/corepack/v1/pnpm/9.15.4" go test -count=1 -run TestFrozenInstallWithNonRootHost ./internal/builder
```
