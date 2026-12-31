package app

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	discovery "k8s.io/api/discovery/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/util/intstr"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/client/interceptor"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/weaver"
)

func TestProtectedPreview(t *testing.T) {
	for _, scenario := range []string{"not scheduled", "not accepting", "mixed replicas", "wrong lineage", "wrong release", "wrong target", "missing target", "wrong approval", "wrong composition digest", "wrong replacement", "stale endpoint", "busy primary", "busy preview", "restart cleanup", "sealed stale", "success"} {
		t.Run(scenario, func(t *testing.T) {
			ctx := t.Context()
			identity := rolloutIdentity{HostStateLineageID: "ff8a9ce5-32b0-4b0e-97ed-70d2ceb90145", RuntimeReleaseDigest: digest, CompositionID: "pi-durable-standard", CompositionDigest: digest, ApprovalDigest: digest}
			target := &identity.CodeArtifactTarget
			target.Format = "weaver-node-v1"
			target.Harness = "pi-durable"
			target.HarnessVersion = "1.3.0"
			target.NodeVersion = "24.20.0"
			target.NodeModuleABI = "137"
			target.Platform = "linux-amd64"
			success := scenario == "success"
			must := func(err error) {
				t.Helper()
				if err != nil {
					t.Fatal(err)
				}
			}
			s, k := testServer(t)
			s.cfg.DrainToken = "test"
			s.cfg.DrainTimeout = 100 * time.Millisecond
			key := types.NamespacedName{Name: "weaver-runtime", Namespace: "weaver"}
			image := "registry.example/host@" + digest
			version := int64(1)
			ev := contract.LockfileEvent{StateDigest: digest, LockVersion: &version, ImageRef: &image}
			api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				_ = json.NewEncoder(w).Encode(contract.LockfileLatest{StateDigest: digest, Status: contract.StatusReady, LockVersion: &version})
			}))
			defer api.Close()
			p := &LockPoller{Server: s, Client: &weaver.Client{BaseURL: api.URL, HTTP: api.Client()}}
			primary := &appsv1.Deployment{}
			must(k.Get(ctx, key, primary))
			primary.UID = "primary"
			primary.Generation = 1
			count := int32(1)
			primary.Spec.Replicas = &count
			primary.Spec.Selector = &metav1.LabelSelector{MatchLabels: map[string]string{"app": "runtime", laneLabel: primaryLane}}
			primary.Spec.Template.Labels = laneSelector(primary, primaryLane)
			zero := intstr.FromInt32(0)
			primary.Spec.Strategy = appsv1.DeploymentStrategy{Type: appsv1.RollingUpdateDeploymentStrategyType, RollingUpdate: &appsv1.RollingUpdateDeployment{MaxUnavailable: &zero}}
			stale := scenario == "sealed stale"
			if stale {
				primary.Labels = map[string]string{primarySeal: "preview-1"}
			}
			wrongReplacement := scenario == "wrong replacement"
			cleanup := scenario == "restart cleanup" || scenario == "busy preview" || wrongReplacement
			if cleanup {
				setContainerImage(primary, s.cfg.RuntimeContainer, image)
			}
			must(k.Update(ctx, primary))
			ready := func(dep *appsv1.Deployment, ip string) {
				n := *dep.Spec.Replicas
				dep.Status = appsv1.DeploymentStatus{ObservedGeneration: 1, AvailableReplicas: n, UpdatedReplicas: n, Replicas: n}
				must(k.Status().Update(ctx, dep))
				labels := dep.Spec.Selector.MatchLabels
				rs := &appsv1.ReplicaSet{ObjectMeta: metav1.ObjectMeta{Name: dep.Name + "-rs", UID: dep.UID + "-rs", Namespace: key.Namespace, Labels: labels, OwnerReferences: []metav1.OwnerReference{*metav1.NewControllerRef(dep, appsv1.SchemeGroupVersion.WithKind("Deployment"))}}}
				must(k.Create(ctx, rs))
				pod := &corev1.Pod{ObjectMeta: metav1.ObjectMeta{Name: dep.Name + "-pod", UID: dep.UID + "-pod", Namespace: key.Namespace, Labels: labels, OwnerReferences: []metav1.OwnerReference{*metav1.NewControllerRef(rs, appsv1.SchemeGroupVersion.WithKind("ReplicaSet"))}}, Status: corev1.PodStatus{PodIP: ip, ContainerStatuses: []corev1.ContainerStatus{{Name: "runtime", Ready: true}}}}
				must(k.Create(ctx, pod))
				if n == 2 {
					pod.Name += "-other"
					pod.UID += "-other"
					pod.ResourceVersion = ""
					pod.Status.PodIP = "127.0.0.3"
					must(k.Create(ctx, pod))
				}
			}
			ready(primary, "127.0.0.1")
			preview := &appsv1.Deployment{ObjectMeta: metav1.ObjectMeta{Name: key.Name + "-preview", Namespace: key.Namespace, UID: "preview", Generation: 1, Annotations: map[string]string{previewVersion: "1/" + digest, previewIdentity: identity.digest()}, OwnerReferences: []metav1.OwnerReference{*metav1.NewControllerRef(primary, appsv1.SchemeGroupVersion.WithKind("Deployment"))}}, Spec: *primary.Spec.DeepCopy()}
			preview.Spec.Selector.MatchLabels[laneLabel] = previewLane
			preview.Spec.Template.Labels[laneLabel] = previewLane
			setContainerImage(preview, s.cfg.RuntimeContainer, image)
			lane := primaryLane
			endpoint := preview.UID + "-pod"
			if stale {
				preview.Annotations[previewVersion] = "old"
			}
			if cleanup || stale {
				preview.Annotations[previewRouted] = "true"
				lane = previewLane
			}
			if cleanup || stale || scenario == "stale endpoint" {
				endpoint = primary.UID + "-pod"
			}
			if scenario == "mixed replicas" {
				*preview.Spec.Replicas = 2
			}
			if scenario != "not scheduled" && !success {
				must(k.Create(ctx, preview))
				ready(preview, "127.0.0.2")
			}
			svc := &corev1.Service{ObjectMeta: metav1.ObjectMeta{Name: key.Name, Namespace: key.Namespace, UID: "svc"}, Spec: corev1.ServiceSpec{Selector: laneSelector(primary, lane)}}
			must(k.Create(ctx, svc))
			yes := true
			must(k.Create(ctx, &discovery.EndpointSlice{ObjectMeta: metav1.ObjectMeta{Name: "slice", Namespace: key.Namespace, Labels: map[string]string{discovery.LabelServiceName: key.Name}, OwnerReferences: []metav1.OwnerReference{*metav1.NewControllerRef(svc, corev1.SchemeGroupVersion.WithKind("Service"))}}, Endpoints: []discovery.Endpoint{{Conditions: discovery.EndpointConditions{Ready: &yes}, TargetRef: &corev1.ObjectReference{UID: endpoint}}}}))
			// Simulate a Deployment controller and EndpointSlice controller:
			// a successful image change replaces the primary Pod, then the
			// Service switches back to the replacement before preview drain.
			previewSealed := false
			if success {
				s.kube = interceptor.NewClient(k.(client.WithWatch), interceptor.Funcs{
					Delete: func(ctx context.Context, c client.WithWatch, obj client.Object, opts ...client.DeleteOption) error {
						if !previewSealed || obj.GetLabels()[retiringPreview] != string(preview.UID) {
							t.Fatal("delete before sealed retirement")
						}
						must(c.Delete(ctx, obj, opts...))
						return io.ErrUnexpectedEOF
					},
					Create: func(ctx context.Context, c client.WithWatch, obj client.Object, opts ...client.CreateOption) error {
						d := obj.(*appsv1.Deployment)
						if d.Annotations[previewIdentity] != identity.digest() || !previewMatches(preview, d) || d.Spec.Selector.MatchLabels[laneLabel] != previewLane || !metav1.IsControlledBy(d, primary) {
							t.Fatal("incorrect preview")
						}
						d.UID = preview.UID
						d.Generation = 1
						must(c.Create(ctx, d, opts...))
						ready(d.DeepCopy(), "127.0.0.2")
						return nil
					},
					Update: func(ctx context.Context, c client.WithWatch, obj client.Object, opts ...client.UpdateOption) error {
						must(c.Update(ctx, obj, opts...))
						if obj.GetUID() == primary.UID && obj.GetLabels()[primarySeal] == "" {
							var pod corev1.Pod
							must(c.Get(ctx, types.NamespacedName{Name: primary.Name + "-pod", Namespace: key.Namespace}, &pod))
							must(c.Delete(ctx, &pod))
							pod.UID = "replacement"
							pod.ResourceVersion = ""
							must(c.Create(ctx, &pod))
						}
						if obj.GetUID() == svc.UID && obj.(*corev1.Service).Spec.Selector[laneLabel] == primaryLane {
							var slice discovery.EndpointSlice
							must(c.Get(ctx, types.NamespacedName{Name: "slice", Namespace: key.Namespace}, &slice))
							slice.Endpoints[0].TargetRef.UID = "replacement"
							must(c.Update(ctx, &slice))
						}
						return nil
					},
				})
			}
			old := drainHTTP
			t.Cleanup(func() { drainHTTP = old })
			held, released := false, false
			var order []string
			drainHTTP = &http.Client{Transport: drainTransport(func(r *http.Request) (*http.Response, error) {
				var body map[string]string
				must(json.NewDecoder(r.Body).Decode(&body))
				isPrimary := r.URL.Hostname() == "127.0.0.1"
				if body["action"] == "seal" && !isPrimary {
					if body["owner"] != string(preview.UID) {
						t.Fatal("wrong preview owner")
					}
					previewSealed = true
				}
				if body["action"] == "hold" {
					held = true
					order = append(order, r.URL.Hostname())
					must(k.Get(ctx, key, svc))
					if (!success && isPrimary == (cleanup || stale)) || (svc.Spec.Selector[laneLabel] == primaryLane) == isPrimary {
						t.Fatal("hold on serving lane")
					}
				}
				if body["action"] == "release" {
					if stale {
						must(k.Get(ctx, key, primary))
						if primary.Labels[primarySeal] != "recover-preview-1" || body["owner"] != "preview" || !isPrimary {
							t.Fatal("unfenced release")
						}
					}
					released = true
				}
				busy := strings.HasPrefix(scenario, "busy")
				reported := identity
				if isPrimary && wrongReplacement {
					reported.CompositionID = "incompatible"
				}
				if !isPrimary {
					switch scenario {
					case "mixed replicas":
						if r.URL.Hostname() == "127.0.0.3" {
							reported.CodeArtifactTarget.Platform = "linux-arm64"
						}
					case "wrong lineage":
						reported.HostStateLineageID = "ff8a9ce5-32b0-4b0e-97ed-70d2ceb90146"
					case "wrong release":
						reported.RuntimeReleaseDigest = "sha256:" + strings.Repeat("f", 64)
					case "wrong target":
						reported.CodeArtifactTarget.NodeModuleABI = "138"
					case "missing target":
						reported.CodeArtifactTarget.HarnessVersion = ""
					case "wrong composition digest":
						reported.CompositionDigest = "sha256:" + strings.Repeat("e", 64)
					case "wrong approval":
						reported.ApprovalDigest = "sha256:" + strings.Repeat("f", 64)
					}
				}
				reply, _ := json.Marshal(drainStatus{rolloutIdentity: reported, RuntimeID: s.cfg.WeaverRuntimeID, Owner: body["owner"], Instance: "test", Busy: &busy, Accepting: isPrimary || scenario != "not accepting"})
				return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(string(reply)))}, nil
			})}
			err := p.rollout(ctx, ev)
			if scenario == "mixed replicas" && (err == nil || !strings.Contains(err.Error(), "identity differs")) {
				t.Fatalf("missed incompatible replica: %v", err)
			}
			if success && strings.Join(order, ",") != "127.0.0.1,127.0.0.2" {
				t.Fatalf("unexpected hold order %v: %v", order, err)
			}
			if (err == nil) != (success || scenario == "restart cleanup") {
				t.Fatalf("unexpected result %v", err)
			}
			if held != (success || stale || cleanup && !wrongReplacement || scenario == "busy primary") || released != (stale || strings.HasPrefix(scenario, "busy")) {
				t.Fatalf("held=%v released=%v err=%v", held, released, err)
			}
			must(k.Get(ctx, key, svc))
			must(k.Get(ctx, key, primary))
			wantLane := primaryLane
			if wrongReplacement {
				wantLane = previewLane
			}
			if svc.Spec.Selector[laneLabel] != wantLane || (primary.Spec.Template.Spec.Containers[0].Image == image) != (cleanup || success) {
				t.Fatalf("unsafe primary or route: %v", err)
			}
			err = k.Get(ctx, client.ObjectKeyFromObject(preview), preview)
			if apierrors.IsNotFound(err) != (success || stale || scenario == "restart cleanup" || scenario == "not scheduled") {
				t.Fatalf("preview cleanup %v", err)
			}
		})
	}
}
