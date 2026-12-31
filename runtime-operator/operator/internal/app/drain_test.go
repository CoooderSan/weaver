package app

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/util/intstr"
	"sigs.k8s.io/controller-runtime/pkg/client"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/weaver"
)

type drainTransport func(*http.Request) (*http.Response, error)

func (f drainTransport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestRolloutGuard(t *testing.T) {
	for _, scenario := range []string{"busy", "missing acknowledgement", "stale", "changed replicas", "watch failure", "idle"} {
		t.Run(scenario, func(t *testing.T) {
			ctx := t.Context()
			labels := map[string]string{"app": "runtime"}
			yes := true
			rs := &appsv1.ReplicaSet{ObjectMeta: metav1.ObjectMeta{Name: "rs", UID: "rs", Namespace: "weaver", Labels: labels, OwnerReferences: []metav1.OwnerReference{{UID: "dep", Controller: &yes}}}}
			pod := &corev1.Pod{ObjectMeta: metav1.ObjectMeta{Name: "host", UID: "host", Namespace: "weaver", Labels: labels, OwnerReferences: []metav1.OwnerReference{{UID: "rs", Controller: &yes}}}, Status: corev1.PodStatus{PodIP: "127.0.0.1", ContainerStatuses: []corev1.ContainerStatus{{Name: "runtime", Ready: true}}}}
			s, k := testServer(t, rs, pod)
			s.cfg.DrainToken = "separate"
			s.cfg.DrainTimeout = 150 * time.Millisecond
			key := types.NamespacedName{Name: "weaver-runtime", Namespace: "weaver"}
			dep := &appsv1.Deployment{}
			if err := k.Get(ctx, key, dep); err != nil {
				t.Fatal(err)
			}
			dep.UID = "dep"
			count := int32(1)
			dep.Spec.Replicas = &count
			dep.Spec.Selector = &metav1.LabelSelector{MatchLabels: labels}
			zero := intstr.FromInt32(0)
			dep.Spec.Strategy = appsv1.DeploymentStrategy{Type: appsv1.RollingUpdateDeploymentStrategyType, RollingUpdate: &appsv1.RollingUpdateDeployment{MaxUnavailable: &zero}}
			if err := k.Update(ctx, dep); err != nil {
				t.Fatal(err)
			}
			dep.Status.AvailableReplicas = 1
			dep.Status.UpdatedReplicas = 1
			if err := k.Status().Update(ctx, dep); err != nil {
				t.Fatal(err)
			}
			image := "registry.example/host@" + digest
			version := int64(1)
			ev := contract.LockfileEvent{StateDigest: digest, LockVersion: &version, ImageRef: &image}
			api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				v := version
				if scenario == "stale" {
					v++
				}
				_ = json.NewEncoder(w).Encode(contract.LockfileLatest{StateDigest: digest, Status: contract.StatusReady, LockVersion: &v})
			}))
			defer api.Close()
			p := &LockPoller{Server: s, Client: &weaver.Client{BaseURL: api.URL, HTTP: api.Client()}}
			old := drainHTTP
			t.Cleanup(func() { drainHTTP = old })
			released, sealed := false, false
			drainHTTP = &http.Client{Transport: drainTransport(func(r *http.Request) (*http.Response, error) {
				if r.Header.Get("Authorization") != "Bearer separate" || r.URL.Host != "127.0.0.1:8092" {
					t.Fatal("incorrect drain target")
				}
				var body map[string]string
				if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
					t.Fatal(err)
				}
				if body["action"] == "seal" {
					sealed = true
				}
				if body["action"] == "release" {
					released = true
				}
				if body["action"] == "hold" && scenario == "changed replicas" {
					if err := k.Delete(ctx, pod); err != nil {
						t.Fatal(err)
					}
				}
				b := scenario == "busy"
				reply := drainStatus{Owner: body["owner"], Instance: "test", RuntimeID: s.cfg.WeaverRuntimeID, Busy: &b}
				if scenario == "missing acknowledgement" {
					reply.Busy = nil
				}
				raw, _ := json.Marshal(reply)
				return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(string(raw)))}, nil
			})}
			if scenario == "watch failure" {
				setContainerImage(dep, s.cfg.RuntimeContainer, image)
				checks := 0
				err := p.replacePrimary(ctx, *dep, ev, "preview-id", func(context.Context) error {
					checks++
					if checks == 3 {
						return errors.New("preview unavailable")
					}
					return nil
				})
				if !errors.Is(err, errPrimaryPending) || released || !sealed {
					t.Fatalf("unsafe barrier: %v sealed=%v released=%v", err, sealed, released)
				}
			} else if scenario == "idle" {
				// Exercise the preflight and the optimistic write separately. A fake client
				// does not create or delete ReplicaSets in response to the image change.
				old, err := p.replicas(ctx, dep)
				if err != nil {
					t.Fatal(err)
				}
				idle, err := p.quiesce(ctx, old, "test")
				if err != nil || !idle {
					t.Fatal(err)
				}
				if !setContainerImage(dep, s.cfg.RuntimeContainer, image) {
					t.Fatal("missing runtime")
				}
				if err = p.prepareRollout(ctx, dep, ev, old, "test"); err != nil {
					t.Fatal(err)
				}
				if err = k.Update(ctx, dep); err != nil {
					t.Fatal(err)
				}
			} else {
				setContainerImage(dep, s.cfg.RuntimeContainer, image)
				err := p.replacePrimary(ctx, *dep, ev, "preview-id", func(context.Context) error { return nil })
				if err == nil || released != (scenario != "changed replicas") {
					t.Fatalf("unsafe update or missing release %v", err)
				}
				if scenario == "busy" && !strings.Contains(err.Error(), "DRAIN_TIMEOUT") {
					t.Fatal(err)
				}
			}
			if err := k.Get(ctx, client.ObjectKeyFromObject(dep), dep); err != nil {
				t.Fatal(err)
			}
			if (dep.Spec.Template.Spec.Containers[0].Image == image) != (scenario == "idle" || scenario == "watch failure") {
				t.Fatal("unexpected runtime image")
			}
		})
	}
}
