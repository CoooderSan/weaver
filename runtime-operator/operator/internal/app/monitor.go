package app

import (
	"context"
	"fmt"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
	batchv1 "k8s.io/api/batch/v1"
	corev1 "k8s.io/api/core/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/types"
)

// Only the leader touches this ephemeral watch. Replaying lock.changed reattaches
// to the same Job (or reports its terminal failure) after a leader change.
type buildWatch struct {
	name, digest string
	attempt      int
}

func (p *LockPoller) watchBuild(ctx context.Context, latest contract.LockfileLatest, eventID int64) error {
	w := &buildWatch{attemptName(latest.StateDigest, latest.BuildAttempts), latest.StateDigest, latest.BuildAttempts}
	key := types.NamespacedName{Namespace: p.cfg.Namespace, Name: w.name}
	var job batchv1.Job
	err := p.kube.Get(ctx, key, &job)
	if apierrors.IsNotFound(err) {
		_, created, err := p.ensureAttempt(ctx, w.digest, w.attempt)
		if err != nil {
			return err
		}
		p.log.Info("watch builder", "id", eventID, "job", w.name, "created", created)
		p.watch = w
		return nil
	}
	if err != nil {
		return err
	}
	if !w.owns(&job) {
		return fmt.Errorf("builder job %s has unexpected identity", w.name)
	}
	p.watch = w
	return p.checkBuild(ctx)
}

func (w *buildWatch) owns(job *batchv1.Job) bool {
	return job.Labels[labelBuilder] == labelValue && job.Annotations[annDigest] == w.digest
}

func (p *LockPoller) checkBuild(ctx context.Context) error {
	w := p.watch
	var job batchv1.Job
	err := p.kube.Get(ctx, types.NamespacedName{Namespace: p.cfg.Namespace, Name: w.name}, &job)
	if err == nil {
		if !w.owns(&job) {
			return fmt.Errorf("builder job %s has unexpected identity", w.name)
		}
		finished := false
		for _, c := range job.Status.Conditions {
			if c.Status == corev1.ConditionTrue && (c.Type == batchv1.JobComplete || c.Type == batchv1.JobFailed) {
				finished = true
			}
		}
		if !finished {
			return nil
		}
	} else if !apierrors.IsNotFound(err) {
		return err
	}
	// Do not count a Job whose callback already advanced the target. The
	// compare-and-set on the platform covers a concurrent or lost HTTP response.
	latest, err := p.Client.Latest(ctx)
	if err != nil {
		return err
	}
	if latest.StateDigest == w.digest && latest.LockVersion == nil && latest.BuildAttempts == w.attempt &&
		(latest.Status == "pending" || latest.Status == contract.StatusFailed) {
		if err := p.Client.ReportBuild(ctx, contract.LockfileBuildRequest{StateDigest: w.digest, BuildStatus: contract.StatusFailed, FailureCode: contract.StatusBuildFailed, ExpectedAttempts: &w.attempt}); err != nil {
			return err
		}
		p.log.Warn("builder finished without a recorded outcome", "job", w.name, "attempt", w.attempt)
	}
	p.watch = nil
	return nil
}
