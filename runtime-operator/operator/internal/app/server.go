package app

import (
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http"
	"strings"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	batchv1 "k8s.io/api/batch/v1"
	corev1 "k8s.io/api/core/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"sigs.k8s.io/controller-runtime/pkg/client"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
)

const (
	labelBuilder = "app.kubernetes.io/name"
	labelValue   = "weaver-runtime-builder"
	// 发布树 annotation 前缀必须是合法 DNS subdomain，与 GitHub 快照身份对齐
	annDigest = "weaver-runtime.github.io/state-digest"

	builderUID     int64 = 1000
	volBuildkitd         = "buildkitd"
	volWorkspace         = "workspace"
	volDocker            = "docker-config"
	mountBuildkitd       = "/home/user/.local/share/buildkit"
	mountWorkspace       = "/workspace"
	mountDocker          = "/home/user/.docker"
	buildkitdFlags       = "--oci-worker-no-process-sandbox"
)

type Config struct {
	Namespace         string
	RuntimeDeployment string
	RuntimeContainer  string
	RuntimeImage      string
	RuntimeBaseImage  string
	BuilderImage      string
	WeaverBaseURL     string
	WeaverToken       string
	WeaverRuntimeID   string
	OperatorURL       string
	RegistryUser      string
	RegistryPassword  string
	RegistryHost      string
	RegistrySecret    string
	RuntimeWorkdir    string
	NpmRegistry       string
	DrainToken        string
	DrainTimeout      time.Duration
}

type Server struct {
	kube client.Client
	cfg  Config
	log  *slog.Logger
}

func New(kube client.Client, cfg Config, log *slog.Logger) *Server {
	if log == nil {
		log = slog.Default()
	}
	return &Server{kube: kube, cfg: cfg, log: log}
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.healthz)
	mux.HandleFunc("POST /lock.changed", s.lockChanged)
	mux.HandleFunc("POST /build-report", s.buildReport)
	return mux
}

func (s *Server) healthz(w http.ResponseWriter, _ *http.Request) {
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte("ok\n"))
}

func (s *Server) lockChanged(w http.ResponseWriter, r *http.Request) {
	var ev contract.LockChanged
	if err := json.NewDecoder(r.Body).Decode(&ev); err != nil {
		http.Error(w, "invalid json", http.StatusBadRequest)
		return
	}
	if ev.Event != "" && ev.Event != contract.EventLockChanged {
		http.Error(w, "event must be lock.changed", http.StatusBadRequest)
		return
	}
	if !contract.ValidDigest(ev.StateDigest) {
		http.Error(w, "stateDigest must be sha256:<64 hex>", http.StatusBadRequest)
		return
	}
	jobName, created, err := s.ensureJob(r.Context(), ev.StateDigest)
	if err != nil {
		s.log.Error("ensure builder job", "err", err, "digest", ev.StateDigest)
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "job": jobName, "created": created})
}

func (s *Server) buildReport(w http.ResponseWriter, r *http.Request) {
	var report contract.BuildReport
	if err := json.NewDecoder(r.Body).Decode(&report); err != nil {
		http.Error(w, "invalid json", http.StatusBadRequest)
		return
	}
	if !contract.ValidDigest(report.StateDigest) {
		http.Error(w, "stateDigest must be sha256:<64 hex>", http.StatusBadRequest)
		return
	}
	// Kept for old builders during rollout. Only the leader consuming an
	// authoritative lock.updated event may change the runtime image.
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "rolled": false})
}

func (s *Server) ensureJob(ctx context.Context, digest string) (name string, created bool, err error) {
	return s.ensureAttempt(ctx, digest, 0)
}

func (s *Server) ensureAttempt(ctx context.Context, digest string, attempt int) (name string, created bool, err error) {
	name = attemptName(digest, attempt)
	return s.createAttempt(ctx, name, digest, attempt)
}

func attemptName(digest string, attempt int) string {
	name := JobName(digest)
	// The failed builder can report before its Job is marked failed. Use a
	// distinct idempotent name per control-plane attempt to avoid losing retries.
	if attempt > 0 {
		name = fmt.Sprintf("%s-r%d", name, attempt)
	}
	return name
}

func (s *Server) createAttempt(ctx context.Context, name, digest string, attempt int) (string, bool, error) {
	key := types.NamespacedName{Namespace: s.cfg.Namespace, Name: name}
	var existing batchv1.Job
	err := s.kube.Get(ctx, key, &existing)
	if err == nil {
		if jobFailed(&existing) {
			if delErr := s.kube.Delete(ctx, &existing); delErr != nil && !apierrors.IsNotFound(delErr) {
				return name, false, delErr
			}
		} else {
			return name, false, nil
		}
	} else if !apierrors.IsNotFound(err) {
		return "", false, err
	}
	job := s.builderJob(name, digest)
	job.Spec.Template.Spec.Containers[0].Env = append(job.Spec.Template.Spec.Containers[0].Env, corev1.EnvVar{Name: "WEAVER_BUILD_ATTEMPT", Value: fmt.Sprint(attempt)})
	if err = s.kube.Create(ctx, job); err != nil {
		if apierrors.IsAlreadyExists(err) {
			return name, false, nil
		}
		return name, false, err
	}
	return name, true, nil
}

func (s *Server) builderJob(name, digest string) *batchv1.Job {
	var backoff int32
	deadline := int64(3600)
	uid := builderUID
	seccomp := corev1.SeccompProfileTypeUnconfined
	apparmor := corev1.AppArmorProfileTypeUnconfined
	mode := int32(0o440)
	mounts := []corev1.VolumeMount{
		{Name: volBuildkitd, MountPath: mountBuildkitd},
		{Name: volWorkspace, MountPath: mountWorkspace},
	}
	volumes := []corev1.Volume{
		{Name: volBuildkitd, VolumeSource: corev1.VolumeSource{EmptyDir: &corev1.EmptyDirVolumeSource{}}},
		{Name: volWorkspace, VolumeSource: corev1.VolumeSource{EmptyDir: &corev1.EmptyDirVolumeSource{}}},
	}
	var pullSecrets []corev1.LocalObjectReference
	if s.cfg.RegistrySecret != "" {
		pullSecrets = []corev1.LocalObjectReference{{Name: s.cfg.RegistrySecret}}
		mounts = append(mounts, corev1.VolumeMount{Name: volDocker, MountPath: mountDocker, ReadOnly: true})
		volumes = append(volumes, corev1.Volume{
			Name: volDocker,
			VolumeSource: corev1.VolumeSource{Secret: &corev1.SecretVolumeSource{
				SecretName:  s.cfg.RegistrySecret,
				DefaultMode: &mode,
				Items: []corev1.KeyToPath{
					{Key: ".dockerconfigjson", Path: "config.json"},
				},
			}},
		})
	}
	return &batchv1.Job{
		ObjectMeta: metav1.ObjectMeta{
			Name:        name,
			Namespace:   s.cfg.Namespace,
			Labels:      map[string]string{labelBuilder: labelValue},
			Annotations: map[string]string{annDigest: digest},
		},
		Spec: batchv1.JobSpec{
			BackoffLimit:          &backoff,
			ActiveDeadlineSeconds: &deadline,
			Template: corev1.PodTemplateSpec{
				ObjectMeta: metav1.ObjectMeta{Labels: map[string]string{labelBuilder: labelValue}},
				Spec: corev1.PodSpec{
					RestartPolicy:    corev1.RestartPolicyNever,
					ImagePullSecrets: pullSecrets,
					SecurityContext: &corev1.PodSecurityContext{
						RunAsUser:  &uid,
						RunAsGroup: &uid,
						FSGroup:    &uid,
					},
					Containers: []corev1.Container{{
						Name:  "builder",
						Image: s.cfg.BuilderImage,
						Env:   s.builderEnv(digest),
						// Rootless BuildKit needs unshare/mount; Unconfined is the documented requirement.
						SecurityContext: &corev1.SecurityContext{
							RunAsUser:  &uid,
							RunAsGroup: &uid,
							SeccompProfile: &corev1.SeccompProfile{
								Type: seccomp,
							},
							AppArmorProfile: &corev1.AppArmorProfile{
								Type: apparmor,
							},
						},
						VolumeMounts: mounts,
					}},
					Volumes: volumes,
				},
			},
		},
	}
}

func (s *Server) builderEnv(digest string) []corev1.EnvVar {
	env := []corev1.EnvVar{
		{Name: "WEAVER_BASE_URL", Value: s.cfg.WeaverBaseURL},
		// shortcut: token in Job env until a Secret exists, then mount it
		{Name: "WEAVER_TOKEN", Value: s.cfg.WeaverToken},
		{Name: "WEAVER_RUNTIME_ID", Value: s.cfg.WeaverRuntimeID},
		{Name: "STATE_DIGEST", Value: digest},
		{Name: "RUNTIME_IMAGE", Value: s.cfg.RuntimeImage},
		{Name: "RUNTIME_BASE_IMAGE", Value: s.cfg.RuntimeBaseImage},
		{Name: "OPERATOR_URL", Value: s.cfg.OperatorURL},
		{Name: "BUILDKITD_FLAGS", Value: buildkitdFlags},
	}
	if s.cfg.RuntimeWorkdir != "" {
		env = append(env, corev1.EnvVar{Name: "RUNTIME_WORKDIR", Value: s.cfg.RuntimeWorkdir})
	}
	if s.cfg.NpmRegistry != "" {
		env = append(env, corev1.EnvVar{Name: "NPM_REGISTRY", Value: s.cfg.NpmRegistry})
	}
	if s.cfg.RegistryUser != "" {
		env = append(env,
			corev1.EnvVar{Name: "REGISTRY_USER", Value: s.cfg.RegistryUser},
			corev1.EnvVar{Name: "REGISTRY_PASSWORD", Value: s.cfg.RegistryPassword},
		)
		if s.cfg.RegistryHost != "" {
			env = append(env, corev1.EnvVar{Name: "REGISTRY_HOST", Value: s.cfg.RegistryHost})
		}
	}
	return env
}

func (s *Server) pinRuntime(ctx context.Context, imageRef string) error {
	if s.cfg.RuntimeDeployment == "" {
		return fmt.Errorf("RUNTIME_DEPLOYMENT is empty")
	}
	var dep appsv1.Deployment
	if err := s.kube.Get(ctx, types.NamespacedName{Namespace: s.cfg.Namespace, Name: s.cfg.RuntimeDeployment}, &dep); err != nil {
		return err
	}
	for i, container := range dep.Spec.Template.Spec.Containers {
		if (s.cfg.RuntimeContainer == "" && i == 0) || container.Name == s.cfg.RuntimeContainer {
			if container.Image == imageRef {
				return nil
			}
			break
		}
	}
	if !setContainerImage(&dep, s.cfg.RuntimeContainer, imageRef) {
		return fmt.Errorf("deployment %s has no container %q", s.cfg.RuntimeDeployment, s.cfg.RuntimeContainer)
	}
	return s.kube.Update(ctx, &dep)
}

func setContainerImage(dep *appsv1.Deployment, name, image string) bool {
	cs := dep.Spec.Template.Spec.Containers
	if len(cs) == 0 {
		return false
	}
	if name == "" {
		cs[0].Image = image
		dep.Spec.Template.Spec.Containers = cs
		return true
	}
	for i := range cs {
		if cs[i].Name == name {
			cs[i].Image = image
			dep.Spec.Template.Spec.Containers = cs
			return true
		}
	}
	return false
}

func jobFailed(job *batchv1.Job) bool {
	for _, c := range job.Status.Conditions {
		if c.Type == batchv1.JobFailed && c.Status == corev1.ConditionTrue {
			return true
		}
	}
	return job.Status.Failed > 0
}

func JobName(digest string) string {
	hex := strings.TrimPrefix(digest, "sha256:")
	if len(hex) > 16 {
		hex = hex[:16]
	}
	return "wrt-b-" + strings.ToLower(hex)
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
