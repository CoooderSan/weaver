package builder

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
)

const (
	testDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	testPushed = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
	testLock   = "lockfileVersion: '9.0'\nimporters:\n  .:\n    dependencies:\n      foo: {specifier: 1.0.0, version: 1.0.0}\n"
	testRT     = "rt-1"
)

func TestRunBuildsAndReports(t *testing.T) {
	for _, attempt := range []int{0, 3} {
		t.Run(strconv.Itoa(attempt), func(t *testing.T) { runBuildAndReport(t, attempt) })
	}
}

func runBuildAndReport(t *testing.T, attempt int) {
	var gotAuth, gotRuntime, gotWeaver, gotReport string
	weaver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAuth = r.Header.Get("Authorization")
		gotRuntime = r.Header.Get(contract.HeaderRuntimeID)
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/internal/v1/lockfiles/latest":
			_ = json.NewEncoder(w).Encode(contract.LockfileLatest{
				StateDigest: testDigest,
				Content:     testLock, Status: "pending", BuildAttempts: attempt,
			})
		case r.Method == http.MethodPost && r.URL.Path == "/internal/v1/lockfiles/builds":
			body, _ := io.ReadAll(r.Body)
			gotWeaver = string(body)
			w.WriteHeader(http.StatusOK)
		default:
			http.NotFound(w, r)
		}
	}))
	defer weaver.Close()
	op := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/build-report" || r.Method != http.MethodPost {
			http.NotFound(w, r)
			return
		}
		body, _ := io.ReadAll(r.Body)
		gotReport = string(body)
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	defer op.Close()

	ws := t.TempDir()
	cfg := testCfg(t, weaver.URL, op.URL, ws, fakeBuildctl(t, ws, true, false, testPushed))
	cfg.ExpectedAttempts = &attempt
	if err := Run(t.Context(), cfg, nil); err != nil {
		t.Fatal(err)
	}
	if gotAuth != "Bearer tok" || gotRuntime != testRT {
		t.Fatalf("auth %q runtime %q", gotAuth, gotRuntime)
	}
	lock, err := os.ReadFile(filepath.Join(ws, lockfileName))
	if err != nil {
		t.Fatal(err)
	}
	if string(lock) != testLock {
		t.Fatalf("lockfile %q", lock)
	}
	df, err := os.ReadFile(filepath.Join(ws, "Dockerfile"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(df), "syntax=docker/dockerfile") {
		t.Fatalf("dockerfile must not pull docker.io frontend:\n%s", df)
	}
	install, final, ok := strings.Cut(string(df), "\nFROM registry.example/base:dev\n")
	if !ok || !strings.Contains(install, "USER node\nWORKDIR /tmp/weaver-install") ||
		!strings.Contains(install, "corepack pnpm install --frozen-lockfile") ||
		!strings.Contains(final, "USER root\nWORKDIR /app\nRUN rm -rf node_modules") ||
		!strings.HasSuffix(final, "/tmp/weaver-install/node_modules ./node_modules\nUSER node\n") {
		t.Fatalf("dockerfile:\n%s", df)
	}
	if !strings.Contains(string(df), "--config.dangerouslyAllowAllBuilds=true") || !strings.Contains(string(df), "--config.minimumReleaseAge=0") {
		t.Fatalf("dockerfile missing pnpm install flags:\n%s", df)
	}
	if strings.Contains(gotWeaver, "lockVersion") {
		t.Fatalf("weaver builds must omit lockVersion: %s", gotWeaver)
	}
	var weaverRep contract.LockfileBuildRequest
	if err := json.Unmarshal([]byte(gotWeaver), &weaverRep); err != nil {
		t.Fatal(err)
	}
	if weaverRep.BuildStatus != contract.StatusReady || !strings.HasSuffix(weaverRep.ImageRef, "@"+testPushed) {
		t.Fatalf("weaver report %+v", weaverRep)
	}
	if gotReport != "" {
		t.Fatalf("builder bypassed the release decision: %s", gotReport)
	}
}

func TestRunRejectsExhaustedDigestWithoutAuthorization(t *testing.T) {
	weaver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			t.Errorf("unexpected callback %s", r.URL.Path)
		}
		_ = json.NewEncoder(w).Encode(contract.LockfileLatest{
			StateDigest: testDigest, Content: testLock, Status: contract.StatusFailed, BuildAttempts: 3,
		})
	}))
	defer weaver.Close()
	ws := t.TempDir()
	cfg := testCfg(t, weaver.URL, "", ws, fakeBuildctl(t, ws, false, false, ""))
	for _, attempt := range []int{0, 3} {
		cfg.ExpectedAttempts = &attempt
		if err := Run(t.Context(), cfg, nil); err == nil || !strings.Contains(err.Error(), "retry not authorized") {
			t.Fatalf("attempt=%d err=%v", attempt, err)
		}
	}
}

func TestRunSkipsReadyDigest(t *testing.T) {
	version := int64(2)
	weaver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			t.Error("unexpected build report")
		}
		_ = json.NewEncoder(w).Encode(contract.LockfileLatest{
			StateDigest: testDigest, Content: testLock, Status: contract.StatusReady, LockVersion: &version,
		})
	}))
	defer weaver.Close()
	ws := t.TempDir()
	cfg := testCfg(t, weaver.URL, "", ws, fakeBuildctl(t, ws, false, false, ""))
	if err := Run(t.Context(), cfg, nil); err != nil {
		t.Fatal(err)
	}
}

func TestRunSkipsWhenLatestDiffers(t *testing.T) {
	weaver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/internal/v1/lockfiles/builds" {
			t.Fatal("should not report")
		}
		_ = json.NewEncoder(w).Encode(contract.LockfileLatest{
			StateDigest: "sha256:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
			Content:     testLock,
		})
	}))
	defer weaver.Close()
	op := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {
		t.Fatal("should not report")
	}))
	defer op.Close()
	ws := t.TempDir()
	cfg := testCfg(t, weaver.URL, op.URL, ws, fakeBuildctl(t, ws, false, false, ""))
	if err := Run(t.Context(), cfg, nil); err != nil {
		t.Fatal(err)
	}
}

func TestRunReportsBuildFailed(t *testing.T) {
	var status string
	weaver, op := weaverAndOperator(t, testDigest, &status)
	ws := t.TempDir()
	cfg := testCfg(t, weaver.URL, op.URL, ws, fakeBuildctl(t, ws, false, false, ""))
	if err := Run(t.Context(), cfg, nil); err == nil {
		t.Fatal("expected error")
	}
	if status != contract.StatusBuildFailed {
		t.Fatalf("status %q", status)
	}
}

func TestRunReportsPushFailed(t *testing.T) {
	var status string
	weaver, op := weaverAndOperator(t, testDigest, &status)
	ws := t.TempDir()
	cfg := testCfg(t, weaver.URL, op.URL, ws, fakeBuildctl(t, ws, false, true, ""))
	if err := Run(t.Context(), cfg, nil); err == nil {
		t.Fatal("expected error")
	}
	if status != contract.StatusPushFailed {
		t.Fatalf("status %q", status)
	}
}

func weaverAndOperator(t *testing.T, digest string, status *string) (*httptest.Server, *httptest.Server) {
	t.Helper()
	weaver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/internal/v1/lockfiles/latest":
			_ = json.NewEncoder(w).Encode(contract.LockfileLatest{
				StateDigest: digest,
				Content:     testLock,
			})
		case r.Method == http.MethodPost && r.URL.Path == "/internal/v1/lockfiles/builds":
			var req contract.LockfileBuildRequest
			_ = json.NewDecoder(r.Body).Decode(&req)
			if req.BuildStatus == contract.StatusFailed {
				*status = req.FailureCode
			} else {
				*status = req.BuildStatus
			}
			w.WriteHeader(http.StatusOK)
		default:
			http.NotFound(w, r)
		}
	}))
	t.Cleanup(weaver.Close)
	op := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	}))
	t.Cleanup(op.Close)
	return weaver, op
}

func testCfg(t *testing.T, weaverURL, opURL, ws, buildctl string) Config {
	t.Helper()
	return Config{
		WeaverBaseURL:    weaverURL,
		WeaverToken:      "tok",
		WeaverRuntimeID:  testRT,
		StateDigest:      testDigest,
		RuntimeImage:     "registry.example/weaver-runtime",
		RuntimeBaseImage: "registry.example/base:dev",
		OperatorURL:      opURL,
		Workspace:        ws,
		Workdir:          "/app",
		Buildctl:         buildctl,
		Home:             t.TempDir(),
	}
}

func fakeBuildctl(t *testing.T, ws string, ok, pushFail bool, digest string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "buildctl-daemonless.sh")
	script := `#!/bin/sh
meta=""
while [ "$#" -gt 0 ]; do
  case "$1" in
    --metadata-file) meta="$2"; shift 2 ;;
    *) shift ;;
  esac
done
`
	switch {
	case ok:
		script += `echo '{"containerimage.digest":"` + digest + `"}' > "$meta"
exit 0
`
	case pushFail:
		script += `echo "failed to push: unauthorized" >&2
exit 1
`
	default:
		script += `echo "pnpm ERR_PNPM_OUTDATED_LOCKFILE" >&2
exit 1
`
	}
	if err := os.WriteFile(path, []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	_ = ws
	return path
}
