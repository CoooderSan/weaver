package builder

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
)

// Point WEAVER_TEST_COREPACK_PNPM at Corepack's cached v1/pnpm/9.15.4
// directory. The fixture reproduces the Host's root-owned /app and USER node.
func TestFrozenInstallWithNonRootHost(t *testing.T) {
	cache := os.Getenv("WEAVER_TEST_COREPACK_PNPM")
	if cache == "" {
		t.Skip("set WEAVER_TEST_COREPACK_PNPM to run the offline Docker test")
	}
	dir := t.TempDir()
	if err := os.CopyFS(filepath.Join(dir, "pnpm"), os.DirFS(cache)); err != nil {
		t.Fatal(err)
	}
	const lock = `lockfileVersion: '9.0'
settings:
  autoInstallPeers: true
  excludeLinksFromLockfile: false
importers:
  .:
    dependencies:
      fixture:
        specifier: file:/fixture
        version: file:../../fixture
packages:
  fixture@file:../../fixture:
    resolution: {directory: ../../fixture, type: directory}
snapshots:
  fixture@file:../../fixture: {}
`
	if err := writeDependencies(dir, lock); err != nil {
		t.Fatal(err)
	}
	const base = `FROM node:24.20.0-bookworm-slim AS host
WORKDIR /app
COPY --chown=node:node pnpm /tmp/corepack/v1/pnpm/9.15.4
RUN mkdir -p node_modules/stale /fixture && echo '{"name":"fixture","version":"1.2.3"}' >/fixture/package.json && echo '{"name":"host","scripts":{"preinstall":"test $(id -u) -ne 0 && touch node_modules/.nonroot-install"}}' >package.json
ENV NODE_ENV=production COREPACK_ENABLE_NETWORK=0
USER node
`
	for path, content := range map[string]string{"Dockerfile": base + runtimeDockerfile("host", "/app", ""), lockfileName: lock} {
		if err := os.WriteFile(filepath.Join(dir, path), []byte(content), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	docker := func(args ...string) {
		t.Helper()
		cmd := exec.CommandContext(t.Context(), "docker", args...)
		cmd.Dir = dir
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("docker %v: %v\n%s", args, err, out)
		}
	}
	tag := fmt.Sprintf("weaver-builder-test:%d", os.Getpid())
	docker("build", "--network=none", "-t", tag, ".")
	t.Cleanup(func() {
		if out, err := exec.Command("docker", "image", "rm", tag).CombinedOutput(); err != nil {
			t.Logf("remove test image: %v %s", err, out)
		}
	})
	docker("run", "--rm", "--network=none", tag, "sh", "-ec", `test "$(id -un)" = node
test ! -w package.json
test ! -w node_modules
test -f node_modules/.nonroot-install
test ! -e node_modules/stale
test ! -e pnpm-lock.yaml
test ! -e weaver-dependencies.json
node -e 'if(require("./package.json").dependencies || require("fixture/package.json").version!=="1.2.3") process.exit(1)'`)
}
