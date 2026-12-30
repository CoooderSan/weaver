package main

import (
	"fmt"
	"os"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	batchv1 "k8s.io/api/batch/v1"
	"k8s.io/apimachinery/pkg/runtime"
	clientgoscheme "k8s.io/client-go/kubernetes/scheme"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/healthz"
	"sigs.k8s.io/controller-runtime/pkg/log/zap"
	metricsserver "sigs.k8s.io/controller-runtime/pkg/metrics/server"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/app"
	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/weaver"
)

func main() {
	ctrl.SetLogger(zap.New(zap.UseDevMode(false)))
	log := ctrl.Log.WithName("setup")

	cfg, err := configFromEnv()
	must(err)

	scheme := runtime.NewScheme()
	must(clientgoscheme.AddToScheme(scheme))
	must(appsv1.AddToScheme(scheme))
	must(batchv1.AddToScheme(scheme))

	mgr, err := ctrl.NewManager(ctrl.GetConfigOrDie(), ctrl.Options{
		Scheme:         scheme,
		LeaderElection: true,
		// K8s Lease 名必须是 DNS subdomain；发布树用 github.io 前缀对齐 GitHub 快照身份
		LeaderElectionID:              "weaver-runtime-operator.github.io",
		LeaderElectionReleaseOnCancel: true,
		HealthProbeBindAddress:        ":8081",
		Metrics:                       metricsserver.Options{BindAddress: "0"},
	})
	must(err)
	must(mgr.AddHealthzCheck("healthz", healthz.Ping))
	must(mgr.AddReadyzCheck("readyz", healthz.Ping))

	addr := os.Getenv("LISTEN_ADDR")
	if addr == "" {
		addr = ":8080"
	}
	kube, err := client.New(mgr.GetConfig(), client.Options{Scheme: scheme})
	must(err)
	api := app.New(kube, cfg, nil)
	must(mgr.Add(&app.HTTPServer{Addr: addr, Handler: api.Handler()}))
	must(mgr.Add(&app.LockPoller{
		Server: api,
		Client: &weaver.Client{
			BaseURL:   cfg.WeaverBaseURL,
			Token:     cfg.WeaverToken,
			RuntimeID: cfg.WeaverRuntimeID,
		},
		Interval: 5 * time.Second,
	}))

	log.Info("starting", "addr", addr, "namespace", cfg.Namespace, "deployment", cfg.RuntimeDeployment)
	must(mgr.Start(ctrl.SetupSignalHandler()))
}

func configFromEnv() (app.Config, error) {
	cfg := app.Config{
		DrainTimeout:      30 * time.Minute,
		Namespace:         os.Getenv("NAMESPACE"),
		RuntimeDeployment: os.Getenv("RUNTIME_DEPLOYMENT"),
		RuntimeContainer:  os.Getenv("RUNTIME_CONTAINER"),
		RuntimeImage:      os.Getenv("RUNTIME_IMAGE"),
		RuntimeBaseImage:  os.Getenv("RUNTIME_BASE_IMAGE"),
		BuilderImage:      os.Getenv("BUILDER_IMAGE"),
		WeaverBaseURL:     os.Getenv("WEAVER_BASE_URL"),
		WeaverToken:       os.Getenv("WEAVER_TOKEN"),
		WeaverRuntimeID:   os.Getenv("WEAVER_RUNTIME_ID"),
		OperatorURL:       os.Getenv("OPERATOR_URL"),
		RegistryUser:      os.Getenv("REGISTRY_USER"),
		RegistryPassword:  os.Getenv("REGISTRY_PASSWORD"),
		RegistryHost:      os.Getenv("REGISTRY_HOST"),
		RegistrySecret:    os.Getenv("REGISTRY_SECRET"),
		RuntimeWorkdir:    os.Getenv("RUNTIME_WORKDIR"),
		NpmRegistry:       os.Getenv("NPM_REGISTRY"),
	}
	if timeout := os.Getenv("RUNTIME_DRAIN_TIMEOUT"); timeout != "" {
		duration, err := time.ParseDuration(timeout)
		if err != nil || duration <= 0 {
			return app.Config{}, fmt.Errorf("invalid RUNTIME_DRAIN_TIMEOUT")
		}
		cfg.DrainTimeout = duration
	}
	switch os.Getenv("RUNTIME_DRAIN_ENABLED") {
	case "true":
		cfg.DrainToken = os.Getenv("RUNTIME_DRAIN_TOKEN")
		if cfg.DrainToken == "" {
			return app.Config{}, fmt.Errorf("protected rollout requires RUNTIME_DRAIN_TOKEN")
		}
	case "", "false":
	default:
		return app.Config{}, fmt.Errorf("invalid RUNTIME_DRAIN_ENABLED")
	}
	if cfg.DrainToken != "" && cfg.DrainToken == cfg.WeaverToken {
		return app.Config{}, fmt.Errorf("drain requires a dedicated token")
	}
	for _, pair := range []struct{ name, value string }{
		{"NAMESPACE", cfg.Namespace},
		{"RUNTIME_DEPLOYMENT", cfg.RuntimeDeployment},
		{"RUNTIME_IMAGE", cfg.RuntimeImage},
		{"RUNTIME_BASE_IMAGE", cfg.RuntimeBaseImage},
		{"BUILDER_IMAGE", cfg.BuilderImage},
		{"WEAVER_BASE_URL", cfg.WeaverBaseURL},
		{"WEAVER_TOKEN", cfg.WeaverToken},
		{"WEAVER_RUNTIME_ID", cfg.WeaverRuntimeID},
		{"OPERATOR_URL", cfg.OperatorURL},
	} {
		if pair.value == "" {
			return app.Config{}, fmt.Errorf("missing %s", pair.name)
		}
	}
	return cfg, nil
}

func must(err error) {
	if err != nil {
		panic(err)
	}
}
