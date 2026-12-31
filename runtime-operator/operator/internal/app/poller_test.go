package app

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	batchv1 "k8s.io/api/batch/v1"
	"k8s.io/apimachinery/pkg/types"
	"sigs.k8s.io/controller-runtime/pkg/client"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/weaver"
)

func TestLockPollerChangedCreatesJob(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/internal/v1/lockfiles/latest" {
			latest := contract.LockfileLatest{StateDigest: digest, Status: "pending"}
			_ = json.NewEncoder(w).Encode(latest)
			return
		}
		if r.URL.Path != "/internal/v1/lockfiles/events" {
			http.NotFound(w, r)
			return
		}
		_ = json.NewEncoder(w).Encode(contract.LockfileEventList{Items: []contract.LockfileEvent{{
			ID:          2,
			Event:       contract.EventLockChanged,
			StateDigest: digest,
		}}})
	}))
	defer srv.Close()
	s, kube := testServer(t)
	p := &LockPoller{Server: s, Client: &weaver.Client{BaseURL: srv.URL, Token: "token", RuntimeID: "rt-1", HTTP: srv.Client()}}
	p.poll(t.Context())
	var list batchv1.JobList
	if err := kube.List(t.Context(), &list, client.InNamespace("weaver")); err != nil {
		t.Fatal(err)
	}
	if len(list.Items) != 1 || list.Items[0].Name != JobName(digest) {
		t.Fatalf("jobs=%d", len(list.Items))
	}
	if p.after != 2 {
		t.Fatalf("after=%d", p.after)
	}
}

func TestLockPollerUpdatedPinsImage(t *testing.T) {
	image := "registry.example/weaver-runtime@" + digest
	version := int64(3)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/internal/v1/lockfiles/latest" {
			latest := contract.LockfileLatest{StateDigest: digest, Status: "ready", LockVersion: &version}
			_ = json.NewEncoder(w).Encode(latest)
			return
		}
		_ = json.NewEncoder(w).Encode(contract.LockfileEventList{Items: []contract.LockfileEvent{{
			ID:          9,
			Event:       contract.EventLockUpdated,
			StateDigest: digest,
			ImageRef:    &image, LockVersion: &version,
		}}})
	}))
	defer srv.Close()
	s, kube := testServer(t)
	p := &LockPoller{Server: s, Client: &weaver.Client{BaseURL: srv.URL, Token: "token", RuntimeID: "rt-1", HTTP: srv.Client()}}
	p.poll(t.Context())
	var dep appsv1.Deployment
	if err := kube.Get(t.Context(), types.NamespacedName{Namespace: "weaver", Name: "weaver-runtime"}, &dep); err != nil {
		t.Fatal(err)
	}
	if got := dep.Spec.Template.Spec.Containers[0].Image; got != image {
		t.Fatalf("image %s", got)
	}
}

func TestLockPollerAdvancesCursor(t *testing.T) {
	var after []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got := r.URL.Query().Get("after")
		after = append(after, got)
		if got == "0" || got == "4" {
			_ = json.NewEncoder(w).Encode(contract.LockfileEventList{Items: []contract.LockfileEvent{{
				ID: 5, Event: "noop",
			}}})
			return
		}
		_ = json.NewEncoder(w).Encode(contract.LockfileEventList{})
	}))
	defer srv.Close()
	s, _ := testServer(t)
	p := &LockPoller{Server: s, Client: &weaver.Client{BaseURL: srv.URL, Token: "token", RuntimeID: "rt-1", HTTP: srv.Client()}}
	p.poll(t.Context())
	p.poll(t.Context())
	if p.after != 5 {
		t.Fatalf("after cursor=%d", p.after)
	}
	if len(after) != 3 || after[0] != "0" || after[1] != "5" || after[2] != "4" {
		t.Fatalf("after=%v", after)
	}
}

func TestLockPollerPinsLastUpdatedInBatch(t *testing.T) {
	old := "registry.example/weaver-runtime@sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
	latest := "registry.example/weaver-runtime@" + digest
	version := int64(3)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/internal/v1/lockfiles/latest" {
			latest := contract.LockfileLatest{StateDigest: digest, Status: "ready", LockVersion: &version}
			_ = json.NewEncoder(w).Encode(latest)
			return
		}
		_ = json.NewEncoder(w).Encode(contract.LockfileEventList{Items: []contract.LockfileEvent{
			{ID: 4, Event: contract.EventLockUpdated, ImageRef: &old},
			{ID: 7, Event: contract.EventLockUpdated, ImageRef: &old},
			{ID: 9, Event: contract.EventLockUpdated, StateDigest: digest, LockVersion: &version, ImageRef: &latest},
		}})
	}))
	defer srv.Close()
	s, kube := testServer(t)
	p := &LockPoller{Server: s, Client: &weaver.Client{BaseURL: srv.URL, Token: "token", RuntimeID: "rt-1", HTTP: srv.Client()}}
	if err := p.poll(t.Context()); err != nil {
		t.Fatal(err)
	}
	if p.after != 9 {
		t.Fatalf("after=%d", p.after)
	}
	var dep appsv1.Deployment
	if err := kube.Get(t.Context(), types.NamespacedName{Namespace: "weaver", Name: "weaver-runtime"}, &dep); err != nil {
		t.Fatal(err)
	}
	if got := dep.Spec.Template.Spec.Containers[0].Image; got != latest {
		t.Fatalf("image %s", got)
	}
}

func TestLockPollerResetsCursorAfterTruncate(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/internal/v1/lockfiles/latest" {
			latest := contract.LockfileLatest{StateDigest: digest, Status: "pending"}
			_ = json.NewEncoder(w).Encode(latest)
			return
		}
		after := r.URL.Query().Get("after")
		if after == "9" || after == "8" {
			_ = json.NewEncoder(w).Encode(contract.LockfileEventList{})
			return
		}
		_ = json.NewEncoder(w).Encode(contract.LockfileEventList{Items: []contract.LockfileEvent{{
			ID:          1,
			Event:       contract.EventLockChanged,
			StateDigest: digest,
		}}})
	}))
	defer srv.Close()
	s, kube := testServer(t)
	p := &LockPoller{Server: s, Client: &weaver.Client{BaseURL: srv.URL, Token: "token", RuntimeID: "rt-1", HTTP: srv.Client()}}
	p.after = 9
	if err := p.poll(t.Context()); err != nil {
		t.Fatal(err)
	}
	if p.after != 1 {
		t.Fatalf("after=%d", p.after)
	}
	var list batchv1.JobList
	if err := kube.List(t.Context(), &list, client.InNamespace("weaver")); err != nil {
		t.Fatal(err)
	}
	if len(list.Items) != 1 || list.Items[0].Name != JobName(digest) {
		t.Fatalf("jobs=%d", len(list.Items))
	}
}

func TestLockPollerKeepsCursorWhenIdle(t *testing.T) {
	var after []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		after = append(after, r.URL.Query().Get("after"))
		if r.URL.Query().Get("after") == "9" {
			_ = json.NewEncoder(w).Encode(contract.LockfileEventList{})
			return
		}
		_ = json.NewEncoder(w).Encode(contract.LockfileEventList{Items: []contract.LockfileEvent{{
			ID: 9, Event: "noop",
		}}})
	}))
	defer srv.Close()
	s, kube := testServer(t)
	p := &LockPoller{Server: s, Client: &weaver.Client{BaseURL: srv.URL, Token: "token", RuntimeID: "rt-1", HTTP: srv.Client()}}
	p.after = 9
	if err := p.poll(t.Context()); err != nil {
		t.Fatal(err)
	}
	if p.after != 9 {
		t.Fatalf("after=%d", p.after)
	}
	if len(after) != 2 || after[0] != "9" || after[1] != "8" {
		t.Fatalf("after=%v", after)
	}
	var list batchv1.JobList
	if err := kube.List(t.Context(), &list, client.InNamespace("weaver")); err != nil {
		t.Fatal(err)
	}
	if len(list.Items) != 0 {
		t.Fatalf("jobs=%d", len(list.Items))
	}
}

func TestNextPollDelay(t *testing.T) {
	min, max := 5*time.Second, time.Minute
	if got := nextPollDelay(nil, max, min, max); got != min {
		t.Fatalf("ok delay %s", got)
	}
	if got := nextPollDelay(errors.New("403"), min, min, max); got != 10*time.Second {
		t.Fatalf("backoff %s", got)
	}
	if got := nextPollDelay(errors.New("403"), max, min, max); got != max {
		t.Fatalf("cap %s", got)
	}
}

func TestReplayPagesCannotRollBackOrRebuildReadyTarget(t *testing.T) {
	oldDigest := "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
	old, current := "registry.example/weaver-runtime@"+oldDigest, "registry.example/weaver-runtime@"+digest
	version, late := int64(1), int64(2)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/internal/v1/lockfiles/latest" {
			_ = json.NewEncoder(w).Encode(contract.LockfileLatest{StateDigest: digest, Status: "ready", LockVersion: &version})
			return
		}
		var events []contract.LockfileEvent
		switch r.URL.Query().Get("after") {
		case "0":
			for id := int64(1); id <= 1000; id++ {
				events = append(events, contract.LockfileEvent{ID: id, Event: contract.EventLockChanged, StateDigest: digest})
			}
		case "1000":
			events = []contract.LockfileEvent{
				{ID: 1001, Event: contract.EventLockUpdated, StateDigest: digest, LockVersion: &version, ImageRef: &current},
				{ID: 1002, Event: contract.EventLockUpdated, StateDigest: oldDigest, LockVersion: &late, ImageRef: &old},
			}
		case "1002", "1003":
			events = []contract.LockfileEvent{
				{ID: 1004, Event: contract.EventLockUpdated, StateDigest: oldDigest, LockVersion: &late, ImageRef: &old},
				{ID: 1005, Event: contract.EventLockUpdated, StateDigest: digest, LockVersion: &late, ImageRef: &old},
			}
		case "1004":
			events = []contract.LockfileEvent{{ID: 1005, Event: contract.EventLockUpdated, StateDigest: digest, LockVersion: &late, ImageRef: &old}}
		}
		_ = json.NewEncoder(w).Encode(contract.LockfileEventList{Items: events})
	}))
	defer srv.Close()
	s, k := testServer(t)
	for restart := 0; restart < 2; restart++ {
		p := &LockPoller{Server: s, Client: &weaver.Client{BaseURL: srv.URL, HTTP: srv.Client()}}
		for _, want := range []int64{1000, 1002, 1005, 1005} {
			if err := p.poll(t.Context()); err != nil {
				t.Fatal(err)
			}
			if p.after != want {
				t.Fatalf("cursor=%d want %d", p.after, want)
			}
			if want >= 1002 {
				var d appsv1.Deployment
				if err := k.Get(t.Context(), types.NamespacedName{Namespace: "weaver", Name: "weaver-runtime"}, &d); err != nil {
					t.Fatal(err)
				}
				if got := d.Spec.Template.Spec.Containers[0].Image; got != current {
					t.Fatalf("unexpected image %q", got)
				}
			}
		}
	}
	var jobs batchv1.JobList
	if err := k.List(t.Context(), &jobs); err != nil || len(jobs.Items) != 0 {
		t.Fatalf("unexpected rebuild: %d %v", len(jobs.Items), err)
	}
}

func TestRetryWhileOldJobStillRunningUsesAttemptIdentity(t *testing.T) {
	s, k := testServer(t)
	p := &LockPoller{Server: s}
	events := []contract.LockfileEvent{{ID: 1, Event: contract.EventLockChanged, StateDigest: digest}}
	for _, attempt := range []int{0, 1, 1, 2, 3} {
		latest := contract.LockfileLatest{StateDigest: digest, Status: "failed", BuildAttempts: attempt}
		if attempt == 0 {
			latest.Status = "pending"
		}
		if err := p.applyLatest(t.Context(), events, latest); err != nil {
			t.Fatal(err)
		}
	}
	var jobs batchv1.JobList
	if err := k.List(t.Context(), &jobs); err != nil || len(jobs.Items) != 3 {
		t.Fatalf("automatic count=%d error=%v", len(jobs.Items), err)
	}
	for _, attempt := range []int{3, 3, 4, 4} {
		latest := contract.LockfileLatest{StateDigest: digest, Status: "pending", BuildAttempts: attempt}
		if err := p.applyLatest(t.Context(), events, latest); err != nil {
			t.Fatal(err)
		}
	}
	if err := k.List(t.Context(), &jobs); err != nil || len(jobs.Items) != 5 {
		t.Fatalf("attempt count=%d error=%v", len(jobs.Items), err)
	}
}
