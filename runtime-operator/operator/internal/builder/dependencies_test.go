package builder

import (
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func TestProjectManifest(t *testing.T) {
	dir := t.TempDir()
	for _, bad := range []string{"[]", "importers: {}", "importers: {.: {dependencies: {foo: {}}}}"} {
		if writeDependencies(dir, bad) == nil {
			t.Fatalf("accepted invalid importer %q", bad)
		}
	}
	const lock = `importers:
  ".":
    dependencies:
      foo: {specifier: 1.0.0, version: 1.0.0}
      foo__2.0.0: {specifier: "npm:foo@2.0.0", version: "foo@2.0.0"}
`
	if err := writeDependencies(dir, lock); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(filepath.Join(dir, "weaver-dependencies.json"))
	if err != nil || string(data) != `{"foo":"1.0.0","foo__2.0.0":"npm:foo@2.0.0"}` {
		t.Fatalf("root dependencies: %s (%v)", data, err)
	}
	if !strings.Contains(runtimeDockerfile("base", "/app", ""), projectManifest) {
		t.Fatal("builder missing manifest preparation")
	}
	if _, err := exec.LookPath("node"); err != nil {
		t.Skip("Node required to validate install stage")
	}
	for _, test := range []struct {
		deps string
		ok   bool
	}{{`"foo":"1.0.0"`, true}, {`"foo":"2.0.0"`, false}, {`"bar":"1.0.0"`, false}} {
		err := os.WriteFile(filepath.Join(dir, "package.json"), []byte(`{"name":"demo","dependencies":{`+test.deps+`}}`), 0o600)
		if err != nil {
			t.Fatal(err)
		}
		cmd := exec.Command("node", "-e", projectManifest)
		cmd.Dir = dir
		if out, err := cmd.CombinedOutput(); (err == nil) != test.ok {
			t.Fatalf("deps %s: %v %s", test.deps, err, out)
		}
	}
}

// First run PnpmLockMergeTest, then set WEAVER_TEST_PNPM_CLI to the absolute
// pnpm@9.15.4 .cjs path and WEAVER_TEST_PNPM_STORE to a prewarmed store.
func TestJavaMergeFrozenInstall(t *testing.T) {
	cli := os.Getenv("WEAVER_TEST_PNPM_CLI")
	if cli == "" {
		t.Skip("set WEAVER_TEST_PNPM_CLI to run the offline pnpm integration")
	}
	dir := t.TempDir()
	lock, err := os.ReadFile("../../../../apps/platform-api/target/merged-pnpm-lock.yaml")
	if err != nil {
		t.Fatal(err)
	}
	if err := writeDependencies(dir, string(lock)); err != nil {
		t.Fatal(err)
	}
	for path, data := range map[string][]byte{
		"package.json":   []byte(`{"name":"demo","dependencies":{"ansi-regex":"5.0.1"}}`),
		"pnpm-lock.yaml": lock,
	} {
		if err := os.WriteFile(filepath.Join(dir, path), data, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	run := func(args ...string) {
		t.Helper()
		cmd := exec.Command("node", args...)
		cmd.Dir = dir
		if output, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("%v: %s", err, output)
		}
	}
	run("-e", projectManifest)
	args := []string{cli, "install", "--offline", "--frozen-lockfile", "--ignore-scripts"}
	if store := os.Getenv("WEAVER_TEST_PNPM_STORE"); store != "" {
		args = append(args, "--store-dir", store)
	}
	run(args...)
	for name, version := range map[string]string{"ansi-regex": "5.0.1", "ansi-regex__6.4.0": "6.4.0", "ms": "2.1.3"} {
		data, err := os.ReadFile(filepath.Join(dir, "node_modules", name, "package.json"))
		var pkg struct{ Version string }
		if err != nil || json.Unmarshal(data, &pkg) != nil || pkg.Version != version {
			t.Fatalf("%s wanted %s, got %s: %v", name, version, pkg.Version, err)
		}
	}
}
