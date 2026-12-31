package app

import (
	"context"
	"time"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/weaver"
)

// LockPoller is leader-only. Weaver does not POST lock.changed.
type LockPoller struct {
	*Server
	Client   *weaver.Client
	Interval time.Duration
	// Disposable cursor. On restart, only current digest/version pairs can act.
	after int64
	watch *buildWatch
}

func (p *LockPoller) Start(ctx context.Context) error {
	min := p.Interval
	if min <= 0 {
		min = 5 * time.Second
	}
	delay := min
	timer := time.NewTimer(0)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-timer.C:
			err := p.poll(ctx)
			if err != nil && ctx.Err() == nil {
				p.log.Error("runtime reconciliation failed", "cursor", p.after, "error", err)
			}
			delay = nextPollDelay(err, delay, min, time.Minute)
			timer.Reset(delay)
		}
	}
}

func nextPollDelay(err error, cur, min, max time.Duration) time.Duration {
	if err == nil {
		return min
	}
	if cur < min {
		cur = min
	}
	n := cur * 2
	if n > max {
		return max
	}
	return n
}

func (p *LockPoller) NeedLeaderElection() bool { return true }

// poll 使用非空领导权上下文 ctx 处理事件并恢复遗留路由，返回轮询或恢复错误供退避重试
func (p *LockPoller) poll(ctx context.Context) error {
	if p.Client == nil {
		return nil
	}
	// 恢复失败不能阻止就绪事件修复不健康的主池，也不能中断构建跟踪
	var recoveryErr error
	if p.after == 0 {
		recoveryErr = p.recoverPreview(ctx)
	}
	events, err := p.Client.Events(ctx, p.after)
	if err != nil {
		p.log.Error("poll lockfile events", "err", err, "after", p.after)
		return err
	}
	if len(events) == 0 && p.after > 0 {
		// Request the previous cursor, not page one: a full first page
		// cannot tell us whether a cursor above 1000 is stale.
		tail, err := p.Client.Events(ctx, p.after-1)
		if err != nil {
			return err
		}
		if len(tail) == 0 {
			p.log.Info("lockfile event cursor reset", "after", p.after)
			p.after = 0
			return p.poll(ctx)
		}
	}
	if len(events) == 0 && p.after > 0 {
		recoveryErr = p.recoverPreview(ctx)
	}
	if len(events) == 0 && p.watch != nil {
		if err := p.checkBuild(ctx); err != nil {
			return err
		}
	}
	for _, ev := range events {
		if ev.Event != contract.EventLockChanged && ev.Event != contract.EventLockUpdated {
			continue
		}
		latest, err := p.Client.Latest(ctx)
		if err != nil {
			return err
		}
		if err := p.applyLatest(ctx, events, latest); err != nil {
			return err
		}
		break
	}
	if len(events) != 0 {
		p.after = maxEventID(events)
	}
	return recoveryErr
}

// Events are wakeups. One authoritative lookup per page fences stale results
// and collapses bursts of changes before expensive work is scheduled.
func (p *LockPoller) applyLatest(ctx context.Context, events []contract.LockfileEvent, latest contract.LockfileLatest) error {
	for _, ev := range events {
		if ev.StateDigest != latest.StateDigest {
			continue
		}
		switch ev.Event {
		case contract.EventLockChanged:
			if latest.LockVersion != nil || !contract.ValidAttempt(latest.BuildAttempts) ||
				(latest.BuildAttempts >= contract.MaxBuildAttempts && latest.Status != "pending") ||
				(latest.Status != "pending" && latest.Status != contract.StatusFailed) {
				continue
			}
			return p.watchBuild(ctx, latest, ev.ID)

		case contract.EventLockUpdated:
			if latest.Status != contract.StatusReady || latest.LockVersion == nil || ev.LockVersion == nil ||
				*latest.LockVersion != *ev.LockVersion || ev.ImageRef == nil || *ev.ImageRef == "" {
				continue
			}
			p.watch = nil
			return p.rollout(ctx, ev)
		}
	}
	return nil
}

func maxEventID(events []contract.LockfileEvent) int64 {
	var max int64
	for _, ev := range events {
		if ev.ID > max {
			max = ev.ID
		}
	}
	return max
}
