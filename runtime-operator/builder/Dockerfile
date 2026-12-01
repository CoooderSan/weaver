# 从仓库根目录构建：
# docker build -f builder/Dockerfile --build-arg GOPROXY=https://goproxy.cn,direct .
ARG BUILDKIT=moby/buildkit:v0.34.2-rootless
ARG GO_IMAGE=golang:1.24-bookworm

FROM ${GO_IMAGE} AS build
WORKDIR /src
ARG GOPROXY=https://goproxy.cn,direct
ENV GOPROXY=${GOPROXY}
ENV GOSUMDB=sum.golang.google.cn
COPY operator/go.mod operator/go.sum ./
RUN go mod download
COPY operator/ ./
RUN CGO_ENABLED=0 go build -o /weaver-builder ./cmd/builder

FROM ${BUILDKIT}
USER root
COPY --from=build /weaver-builder /usr/local/bin/weaver-builder
RUN chmod 0755 /usr/local/bin/weaver-builder
USER 1000:1000
ENTRYPOINT ["/usr/local/bin/weaver-builder"]
