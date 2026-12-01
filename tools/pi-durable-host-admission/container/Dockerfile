# Isolation probe image for the pi-durable host.
#
# The image contains only the runtime dependencies and the host sources; smoke
# scripts and lockfile tooling stay out so the surface under test is the one that
# would run in production.
# The base is an argument because a cluster may only reach its own registry.
# CI can use the stock image. Build with --build-arg NODE_BASE=<reachable base>.
ARG NODE_BASE=node:24-slim

FROM ${NODE_BASE} AS deps
WORKDIR /build
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts --no-audit --no-fund

FROM ${NODE_BASE}
ENV NODE_ENV=production \
    WEAVER_DATA_DIR=/data
WORKDIR /app
COPY --from=deps /build/node_modules ./node_modules
COPY package.json ./
COPY src ./src
COPY container/probe.mjs ./probe.mjs
RUN chown -R node:node /app /data 2>/dev/null || true
RUN mkdir -p /data && chown -R node:node /data
USER node
EXPOSE 8092
CMD ["node", "src/host.mjs"]
