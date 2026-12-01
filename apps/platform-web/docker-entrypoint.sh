#!/bin/sh
set -eu
if [ -z "${WEAVER_LOCAL_USER_TOKEN:-}" ]; then
  echo "WEAVER_LOCAL_USER_TOKEN is required" >&2
  exit 1
fi
if [ -z "${WEAVER_PLATFORM_API:-}" ]; then
  echo "WEAVER_PLATFORM_API is required" >&2
  exit 1
fi
export NGINX_ENVSUBST_FILTER='^WEAVER_'
exec /docker-entrypoint.sh nginx -g 'daemon off;'
