package weaver

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
)

const testDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

func TestLatestSendsRuntimeHeadersAndAcceptsNullLockVersion(t *testing.T) {
	var gotAuth, gotRuntime, path string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAuth = r.Header.Get("Authorization")
		gotRuntime = r.Header.Get(contract.HeaderRuntimeID)
		path = r.URL.Path
		_, _ = w.Write([]byte(`{"stateDigest":"` + testDigest + `","content":"lock: 1\n","lockVersion":null,"status":"pending"}`))
	}))
	defer srv.Close()
	c := &Client{BaseURL: srv.URL, Token: "tok", RuntimeID: "rt-1", HTTP: srv.Client()}
	got, err := c.Latest(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if path != "/internal/v1/lockfiles/latest" || gotAuth != "Bearer tok" || gotRuntime != "rt-1" {
		t.Fatalf("path=%s auth=%q runtime=%q", path, gotAuth, gotRuntime)
	}
	if got.LockVersion != nil || got.Content != "lock: 1\n" {
		t.Fatalf("%+v", got)
	}
}

func TestEventsPassesAfterCursor(t *testing.T) {
	var after string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		after = r.URL.Query().Get("after")
		_ = json.NewEncoder(w).Encode(contract.LockfileEventList{Items: []contract.LockfileEvent{{
			ID: 4, Event: contract.EventLockChanged, StateDigest: testDigest,
		}}})
	}))
	defer srv.Close()
	c := &Client{BaseURL: srv.URL, Token: "tok", RuntimeID: "rt-1", HTTP: srv.Client()}
	items, err := c.Events(t.Context(), 3)
	if err != nil {
		t.Fatal(err)
	}
	if after != "3" || len(items) != 1 || items[0].ID != 4 {
		t.Fatalf("after=%s items=%+v", after, items)
	}
}

func TestReportBuildOmitsLockVersion(t *testing.T) {
	var raw string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/internal/v1/lockfiles/builds" || r.Method != http.MethodPost {
			http.NotFound(w, r)
			return
		}
		b, _ := io.ReadAll(r.Body)
		raw = string(b)
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"status":"ready"}`))
	}))
	defer srv.Close()
	c := &Client{BaseURL: srv.URL, Token: "tok", RuntimeID: "rt-1", HTTP: srv.Client()}
	err := c.ReportBuild(t.Context(), contract.LockfileBuildRequest{
		StateDigest: testDigest,
		BuildStatus: contract.StatusReady,
		ImageRef:    "registry.example/rt@" + testDigest,
	})
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(raw, "lockVersion") {
		t.Fatalf("must not send lockVersion: %s", raw)
	}
	if !strings.Contains(raw, `"buildStatus":"ready"`) {
		t.Fatalf("body %s", raw)
	}
}
