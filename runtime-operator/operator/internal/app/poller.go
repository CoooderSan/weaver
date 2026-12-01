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
	// shortcut: in-memory cursor; TRUNCATE 后 id 重计时靠 empty+max<after 归零。持久化以后做。
	after int64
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

func (p *LockPoller) poll(ctx context.Context) error {
	if p.Client == nil {
		return nil
	}
	events, err := p.Client.Events(ctx, p.after)
	if err != nil {
		p.log.Error("poll lockfile events", "err", err, "after", p.after)
		return err
	}
	if len(events) == 0 && p.after > 0 {
		head, err := p.Client.Events(ctx, 0)
		if err != nil {
			p.log.Error("poll lockfile events", "err", err, "after", 0)
			return err
		}
		if max := maxEventID(head); max < p.after {
			p.log.Info("lockfile event cursor reset", "after", p.after, "max", max)
			p.after = 0
			events = head
		}
	}
	lastUpd := lastUpdatedIndex(events)
	for i, ev := range events {
		if ev.Event == contract.EventLockUpdated && i != lastUpd {
			p.after = ev.ID
			continue
		}
		if err := p.handleEvent(ctx, ev); err != nil {
			p.log.Error("handle lockfile event", "err", err, "id", ev.ID, "event", ev.Event)
			return err
		}
		p.after = ev.ID
	}
	return nil
}

func lastUpdatedIndex(events []contract.LockfileEvent) int {
	last := -1
	for i, ev := range events {
		if ev.Event == contract.EventLockUpdated && ev.ImageRef != nil && *ev.ImageRef != "" {
			last = i
		}
	}
	return last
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

func (p *LockPoller) handleEvent(ctx context.Context, ev contract.LockfileEvent) error {
	switch ev.Event {
	case contract.EventLockChanged:
		if !contract.ValidDigest(ev.StateDigest) {
			p.log.Error("lock.changed digest invalid", "id", ev.ID, "digest", ev.StateDigest)
			return nil
		}
		name, created, err := p.ensureJob(ctx, ev.StateDigest)
		if err != nil {
			return err
		}
		p.log.Info("lock.changed", "id", ev.ID, "digest", ev.StateDigest, "job", name, "created", created)
		return nil
	case contract.EventLockUpdated:
		if ev.ImageRef == nil || *ev.ImageRef == "" {
			p.log.Info("lock.updated without imageRef", "id", ev.ID)
			return nil
		}
		if err := p.pinRuntime(ctx, *ev.ImageRef); err != nil {
			return err
		}
		p.log.Info("lock.updated pin", "id", ev.ID, "image", *ev.ImageRef)
		return nil
	default:
		p.log.Info("ignore lockfile event", "id", ev.ID, "event", ev.Event)
		return nil
	}
}
