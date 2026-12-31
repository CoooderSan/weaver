package builder

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/weaver"
)

const (
	defaultWorkspace = "/workspace"
	defaultWorkdir   = "/app"
	defaultBuildctl  = "buildctl-daemonless.sh"
	lockfileName     = "pnpm-lock.yaml"
)

type Config struct {
	ExpectedAttempts *int
	WeaverBaseURL    string
	WeaverToken      string
	WeaverRuntimeID  string
	StateDigest      string
	RuntimeImage     string
	RuntimeBaseImage string
	OperatorURL      string
	Workspace        string
	Workdir          string
	Buildctl         string
	Home             string
	RegistryUser     string
	RegistryPassword string
	RegistryHost     string
	NpmRegistry      string
	HTTPClient       *http.Client
}

func ConfigFromEnv() (Config, error) {
	cfg := Config{
		WeaverBaseURL:    os.Getenv("WEAVER_BASE_URL"),
		WeaverToken:      os.Getenv("WEAVER_TOKEN"),
		WeaverRuntimeID:  os.Getenv("WEAVER_RUNTIME_ID"),
		StateDigest:      os.Getenv("STATE_DIGEST"),
		RuntimeImage:     os.Getenv("RUNTIME_IMAGE"),
		RuntimeBaseImage: os.Getenv("RUNTIME_BASE_IMAGE"),
		OperatorURL:      os.Getenv("OPERATOR_URL"),
		Workspace:        getenv("WORKSPACE", defaultWorkspace),
		Workdir:          getenv("RUNTIME_WORKDIR", defaultWorkdir),
		Buildctl:         getenv("BUILDCTL", defaultBuildctl),
		Home:             os.Getenv("HOME"),
		RegistryUser:     os.Getenv("REGISTRY_USER"),
		RegistryPassword: os.Getenv("REGISTRY_PASSWORD"),
		RegistryHost:     os.Getenv("REGISTRY_HOST"),
		NpmRegistry:      os.Getenv("NPM_REGISTRY"),
	}
	if v := os.Getenv("WEAVER_BUILD_ATTEMPT"); v != "" {
		i, err := strconv.Atoi(v)
		if err != nil || !contract.ValidAttempt(i) {
			return Config{}, fmt.Errorf("invalid WEAVER_BUILD_ATTEMPT")
		}
		cfg.ExpectedAttempts = &i
	}
	for _, pair := range []struct{ name, value string }{
		{"WEAVER_BASE_URL", cfg.WeaverBaseURL},
		{"WEAVER_TOKEN", cfg.WeaverToken},
		{"WEAVER_RUNTIME_ID", cfg.WeaverRuntimeID},
		{"STATE_DIGEST", cfg.StateDigest},
		{"RUNTIME_IMAGE", cfg.RuntimeImage},
		{"RUNTIME_BASE_IMAGE", cfg.RuntimeBaseImage},
	} {
		if pair.value == "" {
			return Config{}, fmt.Errorf("missing %s", pair.name)
		}
	}
	if !contract.ValidDigest(cfg.StateDigest) {
		return Config{}, fmt.Errorf("STATE_DIGEST must be sha256:<64 hex>")
	}
	return cfg, nil
}

func Run(ctx context.Context, cfg Config, log *slog.Logger) error {
	if log == nil {
		log = slog.Default()
	}
	if cfg.HTTPClient == nil {
		cfg.HTTPClient = &http.Client{Timeout: 60 * time.Second}
	}
	if cfg.Workspace == "" {
		cfg.Workspace = defaultWorkspace
	}
	if cfg.Workdir == "" {
		cfg.Workdir = defaultWorkdir
	}
	if cfg.Buildctl == "" {
		cfg.Buildctl = defaultBuildctl
	}
	b := &runner{
		cfg: cfg,
		log: log,
		weaver: &weaver.Client{
			BaseURL:   cfg.WeaverBaseURL,
			Token:     cfg.WeaverToken,
			RuntimeID: cfg.WeaverRuntimeID,
			HTTP:      cfg.HTTPClient,
		},
	}
	return b.run(ctx)
}

type runner struct {
	cfg    Config
	log    *slog.Logger
	weaver *weaver.Client
}

func (b *runner) run(ctx context.Context) error {
	if err := validImageRef("RUNTIME_IMAGE", b.cfg.RuntimeImage); err != nil {
		return b.fail(ctx, contract.StatusBuildFailed, err)
	}
	if err := validImageRef("RUNTIME_BASE_IMAGE", b.cfg.RuntimeBaseImage); err != nil {
		return b.fail(ctx, contract.StatusBuildFailed, err)
	}
	if !strings.HasPrefix(b.cfg.Workdir, "/") {
		return b.fail(ctx, contract.StatusBuildFailed, fmt.Errorf("RUNTIME_WORKDIR must be absolute"))
	}

	latest, err := b.weaver.Latest(ctx)
	if err != nil {
		return b.fail(ctx, contract.StatusBuildFailed, err)
	}
	if latest.StateDigest != b.cfg.StateDigest {
		b.log.Info("latest digest differs, skip", "job", b.cfg.StateDigest, "latest", latest.StateDigest)
		return nil
	}
	if latest.LockVersion != nil || latest.Status == contract.StatusReady {
		b.log.Info("digest already built, skip", "digest", latest.StateDigest)
		return nil
	}
	if !contract.ValidAttempt(latest.BuildAttempts) || (latest.BuildAttempts >= contract.MaxBuildAttempts &&
		(latest.Status != "pending" || b.cfg.ExpectedAttempts == nil || *b.cfg.ExpectedAttempts != latest.BuildAttempts)) {
		return fmt.Errorf("build retry not authorized for attempt %d", latest.BuildAttempts)
	}
	if b.cfg.ExpectedAttempts != nil && *b.cfg.ExpectedAttempts != latest.BuildAttempts {
		b.log.Info("stale build attempt, skip", "attempt", *b.cfg.ExpectedAttempts, "latest", latest.BuildAttempts)
		return nil
	}
	if latest.Content == "" {
		return b.fail(ctx, contract.StatusBuildFailed, fmt.Errorf("lockfile content is empty"))
	}
	if err := os.MkdirAll(b.cfg.Workspace, 0o755); err != nil {
		return b.fail(ctx, contract.StatusBuildFailed, err)
	}
	if err := writeDependencies(b.cfg.Workspace, latest.Content); err != nil {
		return b.fail(ctx, contract.StatusBuildFailed, err)
	}
	if err := os.WriteFile(filepath.Join(b.cfg.Workspace, lockfileName), []byte(latest.Content), 0o644); err != nil {
		return b.fail(ctx, contract.StatusBuildFailed, err)
	}
	if err := os.WriteFile(filepath.Join(b.cfg.Workspace, "Dockerfile"), []byte(runtimeDockerfile(b.cfg.RuntimeBaseImage, b.cfg.Workdir, b.cfg.NpmRegistry)), 0o644); err != nil {
		return b.fail(ctx, contract.StatusBuildFailed, err)
	}
	if err := b.writeDockerConfig(); err != nil {
		return b.fail(ctx, contract.StatusBuildFailed, err)
	}

	digest, stderr, err := b.buildPush(ctx)
	if err != nil {
		status := contract.StatusBuildFailed
		if isPushError(stderr) {
			status = contract.StatusPushFailed
		}
		return b.fail(ctx, status, err)
	}
	imageRef := b.cfg.RuntimeImage
	if !strings.Contains(imageRef, "@") {
		imageRef = imageRef + "@" + digest
	}
	if err := b.weaver.ReportBuild(ctx, contract.LockfileBuildRequest{
		StateDigest: b.cfg.StateDigest,
		BuildStatus: contract.StatusReady,
		ImageRef:    imageRef,
	}); err != nil {
		return err
	}
	b.log.Info("build ok", "image", imageRef)
	return nil
}

func (b *runner) fail(ctx context.Context, status string, cause error) error {
	if reportErr := b.weaver.ReportBuild(ctx, contract.LockfileBuildRequest{
		StateDigest:      b.cfg.StateDigest,
		BuildStatus:      contract.StatusFailed,
		FailureCode:      status,
		ExpectedAttempts: b.cfg.ExpectedAttempts,
	}); reportErr != nil {
		b.log.Error("weaver report failed", "err", reportErr, "status", status)
	}
	return cause
}

func (b *runner) buildPush(ctx context.Context) (digest, stderr string, err error) {
	meta := filepath.Join(b.cfg.Workspace, "meta.json")
	args := []string{
		"build",
		"--frontend", "dockerfile.v0",
		"--local", "context=" + b.cfg.Workspace,
		"--local", "dockerfile=" + b.cfg.Workspace,
		"--opt", "filename=Dockerfile",
		"--output", "type=image,name=" + b.cfg.RuntimeImage + ",push=true",
		"--metadata-file", meta,
		"--progress", "plain",
	}
	cmd := exec.CommandContext(ctx, b.cfg.Buildctl, args...)
	cmd.Dir = b.cfg.Workspace
	out, err := cmd.CombinedOutput()
	stderr = string(out)
	if err != nil {
		return "", stderr, fmt.Errorf("buildctl: %w\n%s", err, stderr)
	}
	raw, err := os.ReadFile(meta)
	if err != nil {
		return "", stderr, fmt.Errorf("read metadata: %w", err)
	}
	var parsed map[string]any
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return "", stderr, fmt.Errorf("parse metadata: %w", err)
	}
	digest, _ = parsed["containerimage.digest"].(string)
	if !contract.ValidDigest(digest) {
		return "", stderr, fmt.Errorf("metadata missing containerimage.digest")
	}
	return digest, stderr, nil
}

func (b *runner) writeDockerConfig() error {
	if b.cfg.RegistryUser == "" || b.cfg.RegistryPassword == "" {
		return nil
	}
	home := b.cfg.Home
	if home == "" {
		home = os.Getenv("HOME")
	}
	if home == "" {
		return fmt.Errorf("HOME is empty, cannot write docker config")
	}
	host := b.cfg.RegistryHost
	if host == "" {
		host = registryHost(b.cfg.RuntimeImage)
	}
	dir := filepath.Join(home, ".docker")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	auth := base64.StdEncoding.EncodeToString([]byte(b.cfg.RegistryUser + ":" + b.cfg.RegistryPassword))
	raw, err := json.Marshal(map[string]any{
		"auths": map[string]any{
			host: map[string]string{"auth": auth},
		},
	})
	if err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(dir, "config.json"), raw, 0o600)
}

func runtimeDockerfile(base, workdir, npmRegistry string) string {
	// The Host runs as node with a root-owned application. Only the scratch
	// manifest is mutable; no dependency lifecycle scripts execute as root.
	reg := "ENV COREPACK_HOME=/tmp/corepack\nENV COREPACK_ENABLE_DOWNLOAD_PROMPT=0\n"
	if npmRegistry != "" {
		reg += fmt.Sprintf("ENV npm_config_registry=%s\nENV COREPACK_NPM_REGISTRY=%s\n", npmRegistry, npmRegistry)
	}
	return fmt.Sprintf(`FROM %s AS install
USER root
WORKDIR %s
RUN mkdir /tmp/weaver-install && cp package.json /tmp/weaver-install/ && chown node:node /tmp/weaver-install /tmp/weaver-install/package.json
USER node
WORKDIR /tmp/weaver-install
COPY --chown=node:node pnpm-lock.yaml weaver-dependencies.json ./
%sRUN node -e '%s'
RUN corepack pnpm install --frozen-lockfile --config.package-import-method=copy --config.dangerouslyAllowAllBuilds=true --config.ignore-scripts=false --config.minimumReleaseAge=0

FROM %s
USER root
WORKDIR %s
RUN rm -rf node_modules
COPY --from=install --chown=root:root /tmp/weaver-install/node_modules ./node_modules
USER node
`, base, workdir, reg, projectManifest, base, workdir)
}

func getenv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func validImageRef(name, ref string) error {
	if ref == "" || strings.ContainsAny(ref, " \n\r\t") {
		return fmt.Errorf("%s is not a valid image ref", name)
	}
	return nil
}

func registryHost(image string) string {
	first, _, _ := strings.Cut(image, "/")
	if strings.ContainsAny(first, ".:") || first == "localhost" {
		return first
	}
	return "https://index.docker.io/v1/"
}

// shortcut: build and push are one buildctl; split when we can detect push after a local export.
func isPushError(stderr string) bool {
	l := strings.ToLower(stderr)
	return strings.Contains(l, "failed to push") || strings.Contains(l, "error pushing")
}
