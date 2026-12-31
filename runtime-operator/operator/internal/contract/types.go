package contract

import "regexp"

// ValidAttempt leaves room for one more failure in Weaver's signed INT counter.
func ValidAttempt(n int) bool { return n >= 0 && n < 2147483647 }

// MaxBuildAttempts is the automatic budget. Weaver explicitly queues manual attempts as pending.
const MaxBuildAttempts = 3

const HeaderRuntimeID = "X-Weaver-Runtime-Id"

// LockChanged is the operator debug ingest. Weaver SSOT is GET /internal/v1/lockfiles/events.
type LockChanged struct {
	Event       string `json:"event"`
	StateDigest string `json:"stateDigest"`
	At          string `json:"at"`
}

// LockfileLatest is GET /internal/v1/lockfiles/latest.
// lockVersion is null until Weaver has assigned a version for the current digest.
type LockfileLatest struct {
	BuildAttempts        int     `json:"buildAttempts"`
	StateDigest          string  `json:"stateDigest"`
	Content              string  `json:"content"`
	Status               string  `json:"status,omitempty"`
	LockVersion          *int64  `json:"lockVersion"`
	LastReadyLockVersion *int64  `json:"lastReadyLockVersion"`
	LastFailureCode      *string `json:"lastFailureCode,omitempty"`
}

type LockfileEvent struct {
	ID          int64   `json:"id"`
	Event       string  `json:"event"`
	StateDigest string  `json:"stateDigest"`
	LockVersion *int64  `json:"lockVersion"`
	ImageRef    *string `json:"imageRef"`
	At          string  `json:"at"`
}

type LockfileEventList struct {
	Items []LockfileEvent `json:"items"`
}

// LockfileBuildRequest is POST /internal/v1/lockfiles/builds. Do not send lockVersion.
type LockfileBuildRequest struct {
	ExpectedAttempts *int   `json:"expectedAttempts,omitempty"`
	StateDigest      string `json:"stateDigest"`
	BuildStatus      string `json:"buildStatus"`
	ImageRef         string `json:"imageRef,omitempty"`
	FailureCode      string `json:"failureCode,omitempty"`
}

// BuildReport is accepted from legacy builders for compatibility only. It never pins images.
type BuildReport struct {
	StateDigest string `json:"stateDigest"`
	LockVersion int64  `json:"lockVersion,omitempty"`
	ImageRef    string `json:"imageRef,omitempty"`
	BuildStatus string `json:"buildStatus"`
}

const (
	EventLockChanged = "lock.changed"
	EventLockUpdated = "lock.updated"

	StatusOK     = "ok"
	StatusReady  = "ready"
	StatusFailed = "failed"

	StatusBuildFailed  = "BUILD_FAILED"
	StatusPushFailed   = "PUSH_FAILED"
	StatusRollTimeout  = "ROLL_TIMEOUT"
	StatusDrainTimeout = "DRAIN_TIMEOUT"
)

var digestRE = regexp.MustCompile(`^sha256:[a-f0-9]{64}$`)

func ValidDigest(s string) bool {
	return digestRE.MatchString(s)
}
