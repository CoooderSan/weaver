# 部署

在 `runtime-operator/` 目录下构建。把 `REGISTRY` / `TAG` 换成你自己的镜像仓库后，部署到命名空间 `weaver`。

镜像与 `pi-durable-host` 使用同一套占位仓库。operator 钉的是已有 Deployment `pi-durable-host`（容器名 `host`）。

```bash
export KUBECONFIG=/path/to/kubeconfig
export REG=REGISTRY
export TAG=TAG
export GOPROXY=https://proxy.golang.org,direct

docker build -f operator/Dockerfile --build-arg GOPROXY=$GOPROXY -t $REG/weaver-runtime-operator:$TAG .
docker build -f builder/Dockerfile --build-arg GOPROXY=$GOPROXY -t $REG/weaver-runtime-builder:$TAG .
docker push $REG/weaver-runtime-operator:$TAG
docker push $REG/weaver-runtime-builder:$TAG

# Job 镜像建议钉 digest，避免同 tag 在不同节点是两份层。
DIGEST=$(docker image inspect --format '{{index .RepoDigests 0}}' $REG/weaver-runtime-builder:$TAG)
# 把 deploy/weaver.yaml 的 BUILDER_IMAGE 换成 $DIGEST，并把其余 REGISTRY/TAG 占位换成 $REG/$TAG 后再 apply。

kubectl apply -f deploy/weaver.yaml
kubectl -n weaver rollout status deploy/weaver-runtime-operator
```

operator 选主轮询 Weaver `GET /internal/v1/lockfiles/events`。若 Platform API 尚未提供这些路由，轮询 4xx 会退避到 1 分钟一次。人工重试使用 [Weaver 重试接口](../docs/contract.md#人工重试)。

探活：

```bash
kubectl -n weaver port-forward svc/weaver-runtime-operator 8080:8080
curl -sS http://127.0.0.1:8080/healthz
```
