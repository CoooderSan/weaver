package app

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	appsv1 "k8s.io/api/apps/v1"
	batchv1 "k8s.io/api/batch/v1"
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
)

const digest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

func postJSON(path string, body []byte) *http.Request {
	req := httptest.NewRequest(http.MethodPost, path, bytes.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	return req
}

func testServer(t *testing.T, objs ...client.Object) (*Server, client.Client) {
	t.Helper()
	objs = append(objs, &appsv1.Deployment{
		ObjectMeta: metav1.ObjectMeta{Name: "weaver-runtime", Namespace: "weaver"},
		Spec: appsv1.DeploymentSpec{
			Template: corev1.PodTemplateSpec{
				Spec: corev1.PodSpec{
					Containers: []corev1.Container{{Name: "runtime", Image: "registry.example/weaver-runtime:old"}},
				},
			},
		},
	})
	kube := fake.NewClientBuilder().WithScheme(NewScheme()).WithObjects(objs...).Build()
	s := New(kube, Config{
		Namespace:         "weaver",
		RuntimeDeployment: "weaver-runtime",
		RuntimeImage:      "registry.example/weaver-runtime",
		RuntimeBaseImage:  "registry.example/weaver-runtime-base:dev",
		BuilderImage:      "registry.example/weaver-runtime-builder:dev",
		WeaverBaseURL:     "http://weaver.example",
		WeaverToken:       "token",
		WeaverRuntimeID:   "rt-1",
		OperatorURL:       "http://operator.weaver.svc:8080",
	}, nil)
	return s, kube
}

func TestLockChangedCreatesOneJob(t *testing.T) {
	s, kube := testServer(t)
	h := s.Handler()
	body, _ := json.Marshal(contract.LockChanged{Event: contract.EventLockChanged, StateDigest: digest, At: "2026-11-09T09:00:00Z"})
	for i := 0; i < 2; i++ {
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, postJSON("/lock.changed", body))
		if rec.Code != http.StatusOK {
			t.Fatalf("POST %d: %d %s", i, rec.Code, rec.Body.String())
		}
	}
	var list batchv1.JobList
	if err := kube.List(t.Context(), &list, client.InNamespace("weaver")); err != nil {
		t.Fatal(err)
	}
	if len(list.Items) != 1 {
		t.Fatalf("jobs=%d want 1", len(list.Items))
	}
	if list.Items[0].Name != JobName(digest) {
		t.Fatalf("job name %s", list.Items[0].Name)
	}
}

func TestLockChangedRecreatesFailedJob(t *testing.T) {
	name := JobName(digest)
	s, kube := testServer(t, &batchv1.Job{
		ObjectMeta: metav1.ObjectMeta{Name: name, Namespace: "weaver"},
		Status:     batchv1.JobStatus{Failed: 1},
	})
	body, _ := json.Marshal(contract.LockChanged{StateDigest: digest})
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, postJSON("/lock.changed", body))
	if rec.Code != http.StatusOK {
		t.Fatalf("code %d %s", rec.Code, rec.Body.String())
	}
	var job batchv1.Job
	if err := kube.Get(t.Context(), types.NamespacedName{Namespace: "weaver", Name: name}, &job); err != nil {
		t.Fatal(err)
	}
	if job.Status.Failed != 0 {
		t.Fatalf("expected new job, failed=%d", job.Status.Failed)
	}
	if job.Spec.Template.Spec.Containers[0].Image != "registry.example/weaver-runtime-builder:dev" {
		t.Fatalf("builder image %s", job.Spec.Template.Spec.Containers[0].Image)
	}
}

func TestLegacyBuildReportCannotPinDeployment(t *testing.T) {
	s, kube := testServer(t)
	image := "registry.example/weaver-runtime@sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
	body, _ := json.Marshal(contract.BuildReport{
		StateDigest: digest,
		LockVersion: 3,
		ImageRef:    image,
		BuildStatus: contract.StatusOK,
	})
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, postJSON("/build-report", body))
	if rec.Code != http.StatusOK {
		t.Fatalf("code %d %s", rec.Code, rec.Body.String())
	}
	var dep appsv1.Deployment
	if err := kube.Get(t.Context(), types.NamespacedName{Namespace: "weaver", Name: "weaver-runtime"}, &dep); err != nil {
		t.Fatal(err)
	}
	if got := dep.Spec.Template.Spec.Containers[0].Image; got != "registry.example/weaver-runtime:old" {
		t.Fatalf("image %s", got)
	}
}

func TestBuildReportFailedDoesNotRoll(t *testing.T) {
	s, kube := testServer(t)
	body, _ := json.Marshal(contract.BuildReport{
		StateDigest: digest,
		BuildStatus: contract.StatusBuildFailed,
	})
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, postJSON("/build-report", body))
	if rec.Code != http.StatusOK {
		t.Fatalf("code %d %s", rec.Code, rec.Body.String())
	}
	var dep appsv1.Deployment
	if err := kube.Get(t.Context(), types.NamespacedName{Namespace: "weaver", Name: "weaver-runtime"}, &dep); err != nil {
		t.Fatal(err)
	}
	if got := dep.Spec.Template.Spec.Containers[0].Image; got != "registry.example/weaver-runtime:old" {
		t.Fatalf("image changed to %s", got)
	}
}

func TestJobName(t *testing.T) {
	if got := JobName(digest); got != "wrt-b-aaaaaaaaaaaaaaaa" {
		t.Fatalf("got %s", got)
	}
}

func TestBuilderJobRootlessBuildKit(t *testing.T) {
	s, kube := testServer(t)
	body, _ := json.Marshal(contract.LockChanged{StateDigest: digest})
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, postJSON("/lock.changed", body))
	if rec.Code != http.StatusOK {
		t.Fatalf("code %d %s", rec.Code, rec.Body.String())
	}
	var job batchv1.Job
	if err := kube.Get(t.Context(), types.NamespacedName{Namespace: "weaver", Name: JobName(digest)}, &job); err != nil {
		t.Fatal(err)
	}
	pod := job.Spec.Template.Spec
	if pod.SecurityContext == nil || pod.SecurityContext.RunAsUser == nil || *pod.SecurityContext.RunAsUser != builderUID {
		t.Fatalf("pod runAsUser want %d", builderUID)
	}
	if len(pod.Containers) != 1 {
		t.Fatalf("containers=%d", len(pod.Containers))
	}
	c := pod.Containers[0]
	env := map[string]string{}
	for _, e := range c.Env {
		env[e.Name] = e.Value
	}
	if env["BUILDKITD_FLAGS"] != buildkitdFlags {
		t.Fatalf("BUILDKITD_FLAGS %q", env["BUILDKITD_FLAGS"])
	}
	if env["OPERATOR_URL"] != "http://operator.weaver.svc:8080" {
		t.Fatalf("OPERATOR_URL %q", env["OPERATOR_URL"])
	}
	if env["WEAVER_RUNTIME_ID"] != "rt-1" {
		t.Fatalf("WEAVER_RUNTIME_ID %q", env["WEAVER_RUNTIME_ID"])
	}
	if _, ok := env["NPM_REGISTRY"]; ok {
		t.Fatalf("NPM_REGISTRY should be omitted when empty")
	}
	if env["RUNTIME_BASE_IMAGE"] != "registry.example/weaver-runtime-base:dev" {
		t.Fatalf("RUNTIME_BASE_IMAGE %q", env["RUNTIME_BASE_IMAGE"])
	}
	if env["STATE_DIGEST"] != digest {
		t.Fatalf("STATE_DIGEST %q", env["STATE_DIGEST"])
	}
	sc := c.SecurityContext
	if sc == nil || sc.SeccompProfile == nil || sc.SeccompProfile.Type != corev1.SeccompProfileTypeUnconfined {
		t.Fatal("want seccomp Unconfined")
	}
	if sc.AppArmorProfile == nil || sc.AppArmorProfile.Type != corev1.AppArmorProfileTypeUnconfined {
		t.Fatal("want apparmor Unconfined")
	}
	mounts := map[string]string{}
	for _, m := range c.VolumeMounts {
		mounts[m.Name] = m.MountPath
	}
	if mounts[volBuildkitd] != mountBuildkitd || mounts[volWorkspace] != mountWorkspace {
		t.Fatalf("mounts %#v", mounts)
	}
}

// TestBuilderJobMountsRegistrySecret 确认构建 Job 会挂载配置中的镜像拉取 Secret。
// RegistrySecret 使用发布树占位名 registry-secret，而不是任何云厂商专用 Secret 名。
func TestBuilderJobMountsRegistrySecret(t *testing.T) {
	s, kube := testServer(t)
	s.cfg.RegistrySecret = "registry-secret"
	body, _ := json.Marshal(contract.LockChanged{StateDigest: digest})
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, postJSON("/lock.changed", body))
	if rec.Code != http.StatusOK {
		t.Fatalf("code %d %s", rec.Code, rec.Body.String())
	}
	var job batchv1.Job
	if err := kube.Get(t.Context(), types.NamespacedName{Namespace: "weaver", Name: JobName(digest)}, &job); err != nil {
		t.Fatal(err)
	}
	pod := job.Spec.Template.Spec
	if len(pod.ImagePullSecrets) != 1 || pod.ImagePullSecrets[0].Name != "registry-secret" {
		t.Fatalf("pull secrets %#v", pod.ImagePullSecrets)
	}
	found := false
	for _, m := range pod.Containers[0].VolumeMounts {
		if m.Name == volDocker && m.MountPath == mountDocker {
			found = true
		}
	}
	if !found {
		t.Fatal("missing docker-config mount")
	}
}
