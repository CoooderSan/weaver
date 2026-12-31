package app

import (
	"encoding/json"
	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/weaver"
	batchv1 "k8s.io/api/batch/v1"
	corev1 "k8s.io/api/core/v1"
	"net/http"
	"net/http/httptest"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sync/atomic"
	"testing"
)

func TestUnreportedJobOnIdlePoll(t *testing.T) {
	for _, tc := range []string{"dead", "deleted", "lost-response", "already-reported", "replayed"} {
		t.Run(tc, func(t *testing.T) {
			s, k := testServer(t)
			var reports atomic.Int32
			var calls atomic.Int32
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case "/internal/v1/lockfiles/events":
					var items []contract.LockfileEvent
					if r.URL.Query().Get("after") == "0" {
						items = []contract.LockfileEvent{{Event: contract.EventLockChanged, ID: 1, StateDigest: digest}}
					}
					_ = json.NewEncoder(w).Encode(contract.LockfileEventList{Items: items})
				case "/internal/v1/lockfiles/latest":
					latest := contract.LockfileLatest{Status: "pending", StateDigest: digest}
					if calls.Add(1) > 1 && (tc == "already-reported" || reports.Load() > 0) {
						latest.BuildAttempts = 1
						latest.Status = contract.StatusFailed
					}
					_ = json.NewEncoder(w).Encode(latest)
				case "/internal/v1/lockfiles/builds":
					var b contract.LockfileBuildRequest
					if json.NewDecoder(r.Body).Decode(&b) != nil || b.ExpectedAttempts == nil || *b.ExpectedAttempts != 0 || b.StateDigest != digest || b.FailureCode != contract.StatusBuildFailed {
						t.Error("bad failure report")
					}
					reports.Add(1)
					if tc == "lost-response" {
						w.WriteHeader(503)
					}
				default:
					t.Errorf("unknown path %s", r.URL.Path)
				}
			}))
			defer srv.Close()
			p := &LockPoller{Server: s, Client: &weaver.Client{BaseURL: srv.URL, HTTP: srv.Client()}}
			ctx := t.Context()
			if err := p.poll(ctx); err != nil {
				t.Fatal(err)
			}
			if err := p.poll(ctx); err != nil || reports.Load() != 0 {
				t.Fatal("live job counted as failed", err)
			}
			var job batchv1.Job
			if err := k.Get(ctx, client.ObjectKey{Namespace: "weaver", Name: JobName(digest)}, &job); err != nil {
				t.Fatal(err)
			}
			if tc == "deleted" {
				if err := k.Delete(ctx, &job); err != nil {
					t.Fatal(err)
				}
			} else {
				job.Status.Conditions = []batchv1.JobCondition{{Type: batchv1.JobFailed, Status: corev1.ConditionTrue}}
				if err := k.Status().Update(ctx, &job); err != nil {
					t.Fatal(err)
				}
			}
			if tc == "replayed" {
				p = &LockPoller{Server: s, Client: p.Client}
			}
			if err := p.poll(ctx); (err != nil) != (tc == "lost-response") {
				t.Fatalf("report error %v", err)
			}
			if err := p.poll(ctx); err != nil {
				t.Fatal(err)
			}
			want := int32(1)
			if tc == "already-reported" {
				want = 0
			}
			if reports.Load() != want || p.watch != nil {
				t.Fatalf("reports=%d watch=%v", reports.Load(), p.watch)
			}
		})
	}
}
