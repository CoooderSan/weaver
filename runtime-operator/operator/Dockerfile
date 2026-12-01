# 从仓库根目录构建：
# docker build -f operator/Dockerfile --build-arg GOPROXY=https://goproxy.cn,direct .
ARG GO_IMAGE=golang:1.24-bookworm

FROM ${GO_IMAGE} AS build
WORKDIR /src
ARG GOPROXY=https://goproxy.cn,direct
ENV GOPROXY=${GOPROXY}
ENV GOSUMDB=sum.golang.google.cn
COPY operator/go.mod operator/go.sum ./
RUN go mod download
COPY operator/ ./
RUN CGO_ENABLED=0 go build -o /weaver-runtime-operator ./cmd/operator

FROM alpine:3.21
RUN apk add --no-cache ca-certificates \
    && adduser -D -u 65532 nonroot
COPY --from=build /weaver-runtime-operator /usr/local/bin/weaver-runtime-operator
USER 65532:65532
ENTRYPOINT ["/usr/local/bin/weaver-runtime-operator"]
