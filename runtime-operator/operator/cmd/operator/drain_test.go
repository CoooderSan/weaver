package main

import (
	"testing"
	"time"
)

func TestProtectedRolloutConfig(t *testing.T) {
	for _, key := range []string{"NAMESPACE", "RUNTIME_DEPLOYMENT", "RUNTIME_IMAGE", "RUNTIME_BASE_IMAGE", "BUILDER_IMAGE", "WEAVER_BASE_URL", "WEAVER_TOKEN", "WEAVER_RUNTIME_ID", "OPERATOR_URL"} {
		t.Setenv(key, "test")
	}
	t.Setenv("RUNTIME_DRAIN_ENABLED", "true")
	t.Setenv("RUNTIME_DRAIN_TIMEOUT", "")
	for _, token := range []string{"", "test"} {
		t.Setenv("RUNTIME_DRAIN_TOKEN", token)
		if _, err := configFromEnv(); err == nil {
			t.Fatal("accepted missing or reused token")
		}
	}
	t.Setenv("RUNTIME_DRAIN_TOKEN", "other")
	cfg, err := configFromEnv()
	if err != nil || cfg.DrainTimeout != 30*time.Minute || cfg.DrainToken != "other" {
		t.Fatal("missing protected defaults")
	}
	t.Setenv("RUNTIME_DRAIN_TIMEOUT", "0")
	if _, err := configFromEnv(); err == nil {
		t.Fatal("accepted zero budget")
	}
	t.Setenv("RUNTIME_DRAIN_TIMEOUT", "10s")
	t.Setenv("RUNTIME_DRAIN_ENABLED", "false")
	cfg, err = configFromEnv()
	if err != nil || cfg.DrainToken != "" {
		t.Fatal("opt-out failed")
	}
}
