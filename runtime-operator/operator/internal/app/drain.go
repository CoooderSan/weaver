package app

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"net"
	"net/http"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/equality"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"

	"sigs.k8s.io/controller-runtime/pkg/client"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
)

// Use Pod IPs only for replicas owned by the selected Deployment. A Service
// would be unable to attest to each individual replica. Never follow redirects.
type replica struct {
	address  string
	name     string
	restarts int32
}
type drainStatus struct {
	rolloutIdentity
	Owner     string
	RuntimeID string
	Instance  string
	Busy      *bool
	Accepting bool
}

func (p *LockPoller) replicas(ctx context.Context, dep *appsv1.Deployment) (map[types.UID]replica, error) {
	if dep.UID == "" || dep.Spec.Selector == nil {
		return nil, errors.New("missing deployment identity")
	}
	sel, err := metav1.LabelSelectorAsSelector(dep.Spec.Selector)
	if err != nil || sel.Empty() {
		return nil, errors.New("missing deployment selector")
	}
	opts := []client.ListOption{client.InNamespace(dep.Namespace), client.MatchingLabelsSelector{Selector: sel}}
	var sets appsv1.ReplicaSetList
	if err := p.kube.List(ctx, &sets, opts...); err != nil {
		return nil, err
	}
	owners := map[types.UID]bool{}
	for i := range sets.Items {
		rs := &sets.Items[i]
		if metav1.IsControlledBy(rs, dep) {
			owners[rs.UID] = true
		}
	}
	var pods corev1.PodList
	if err := p.kube.List(ctx, &pods, opts...); err != nil {
		return nil, err
	}
	out := map[types.UID]replica{}
	for i := range pods.Items {
		pod := &pods.Items[i]
		ref := metav1.GetControllerOf(pod)
		if ref == nil || !owners[ref.UID] || pod.UID == "" || pod.DeletionTimestamp != nil || net.ParseIP(pod.Status.PodIP) == nil {
			return nil, errors.New("unstable runtime pod set")
		}
		for j, c := range pod.Status.ContainerStatuses {
			if (p.cfg.RuntimeContainer == "" && j == 0) || c.Name == p.cfg.RuntimeContainer {
				if c.Ready {
					out[pod.UID] = replica{address: net.JoinHostPort(pod.Status.PodIP, "8092"), name: pod.Name, restarts: c.RestartCount}
				}
				break
			}
		}
	}
	if dep.Spec.Replicas == nil || int(*dep.Spec.Replicas) != len(out) || len(out) != len(pods.Items) {
		return nil, errors.New("runtime replicas not ready")
	}
	return out, nil
}

var drainHTTP = &http.Client{
	Transport:     &http.Transport{Proxy: nil, DisableKeepAlives: true},
	Timeout:       4 * time.Second,
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

func (p *LockPoller) drainRequest(ctx context.Context, address, owner, action string) (drainStatus, error) {
	data, _ := json.Marshal(map[string]string{"runtimeId": p.cfg.WeaverRuntimeID, "owner": owner, "action": action})
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://"+address+"/runtime/v1/rollout-drain", bytes.NewReader(data))
	if err != nil {
		return drainStatus{}, err
	}
	req.Header.Set("Authorization", "Bearer "+p.cfg.DrainToken)
	req.Header.Set("Content-Type", "application/json")
	res, err := drainHTTP.Do(req)
	if err != nil {
		return drainStatus{}, err
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return drainStatus{}, fmt.Errorf("host drain returned %d", res.StatusCode)
	}
	if action == "release" {
		return drainStatus{}, nil
	}
	var status drainStatus
	if json.NewDecoder(io.LimitReader(res.Body, 1024)).Decode(&status) != nil || status.RuntimeID != p.cfg.WeaverRuntimeID {
		return drainStatus{}, errors.New("invalid runtime identity")
	}
	if action == "status" {
		if !status.Accepting {
			return drainStatus{}, errors.New("host is not accepting submissions")
		}
		return status, nil
	}
	if status.Owner != owner || status.Instance == "" || status.Busy == nil {
		return drainStatus{}, errors.New("incomplete host drain acknowledgement")
	}
	return status, nil
}

// On every pre-update failure release promptly. A lost acknowledgement or
// leader crash before sealing leaves only a 60s lease. Seals use the preview UID.
func (p *LockPoller) releaseBarrier(pods map[types.UID]replica, owner string) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	for uid, pod := range pods {
		var current corev1.Pod
		key := types.NamespacedName{Namespace: p.cfg.Namespace, Name: pod.name}
		if err := p.kube.Get(ctx, key, &current); err != nil || current.UID != uid || net.JoinHostPort(current.Status.PodIP, "8092") != pod.address {
			continue
		}
		if _, err := p.drainRequest(ctx, pod.address, owner, "release"); err != nil {
			p.log.Warn("drain release failed; waiting for lease expiry", "error", err)
		}
	}
}

func (p *LockPoller) rollout(ctx context.Context, ev contract.LockfileEvent) error {
	if p.cfg.DrainToken == "" {
		return p.pinRuntime(ctx, *ev.ImageRef)
	}
	var dep appsv1.Deployment
	key := types.NamespacedName{Name: p.cfg.RuntimeDeployment, Namespace: p.cfg.Namespace}
	if err := p.kube.Get(ctx, key, &dep); err != nil {
		return err
	}
	rolling := dep.Spec.Strategy.RollingUpdate
	if dep.Spec.Paused || dep.Spec.Strategy.Type != appsv1.RollingUpdateDeploymentStrategyType ||
		rolling == nil || rolling.MaxUnavailable == nil || rolling.MaxUnavailable.String() != "0" {
		return errors.New("protected rollout requires active rolling update and maxUnavailable=0")
	}
	return p.withPreview(ctx, &dep, ev)
}

var errPrimaryPending = errors.New("primary replacement pending")

// The caller has already moved the Service to a ready preview.
func (p *LockPoller) replacePrimary(ctx context.Context, dep appsv1.Deployment, ev contract.LockfileEvent, owner string, serving func(context.Context) error) error {
	old, err := p.replicas(ctx, &dep)
	if err != nil {
		return err
	}
	if owner == "" {
		return errors.New("missing preview UID")
	}
	committed, attempted := false, false
	defer func() {
		if !attempted {
			p.releaseBarrier(old, owner)
		}
	}()
	deadline, cancel := context.WithTimeout(ctx, p.cfg.DrainTimeout)
	defer cancel()
	for {
		// Reserve half the Host lease for the final authoritative read and update.
		round, stop := context.WithTimeout(deadline, 30*time.Second)
		snapshot, err := p.replicas(round, &dep)
		if err != nil || !maps.Equal(old, snapshot) {
			stop()
			return errors.New("runtime membership changed during drain")
		}
		if err := serving(round); err != nil {
			stop()
			return err
		}
		idle, err := p.quiesce(round, old, owner)
		if err == nil && idle {
			if err = serving(round); err == nil {
				err = p.prepareRollout(round, &dep, ev, old, owner)
				if err == nil {
					attempted = true
					err = p.kube.Update(round, &dep)
					if err != nil {
						// A timeout may hide a committed write. Keep traffic on preview.
						var actual appsv1.Deployment
						check, done := context.WithTimeout(ctx, 5*time.Second)
						readErr := p.kube.Get(check, client.ObjectKeyFromObject(&dep), &actual)
						done()
						if readErr == nil && actual.UID == dep.UID && equality.Semantic.DeepEqual(actual.Spec.Template, dep.Spec.Template) {
							dep, err = actual, nil
						} else if apierrors.IsConflict(err) || apierrors.IsInvalid(err) || apierrors.IsForbidden(err) {
							attempted = false
						}
					}
				}
			}
			committed = attempted && err == nil
		}
		stop()
		if attempted && err != nil {
			return errors.Join(errPrimaryPending, err)
		}
		if deadline.Err() != nil && !committed {
			return fmt.Errorf("%s: %w", contract.StatusDrainTimeout, deadline.Err())
		}
		if err != nil {
			return err
		}
		if committed {
			break
		}
		select {
		case <-deadline.Done():
			return fmt.Errorf("%s: %w", contract.StatusDrainTimeout, deadline.Err())
		case <-time.After(2 * time.Second):
		}
	}
	// A watch failure does not roll back a committed Deployment.
	if err := p.watchReplacement(ctx, &dep, old, owner, serving); err != nil {
		return errors.Join(errPrimaryPending, fmt.Errorf("%s: %w", contract.StatusRollTimeout, err))
	}
	return nil
}

func (p *LockPoller) quiesce(ctx context.Context, pods map[types.UID]replica, owner string) (bool, error) {
	idle := true
	for _, pod := range pods {
		status, err := p.drainRequest(ctx, pod.address, owner, "hold")
		if err != nil {
			return false, err
		}
		if *status.Busy {
			idle = false
		}
	}
	return idle, nil
}

func (p *LockPoller) prepareRollout(ctx context.Context, dep *appsv1.Deployment, ev contract.LockfileEvent, old map[types.UID]replica, owner string) error {
	current, err := p.replicas(ctx, dep)
	if err != nil {
		return err
	}
	if !maps.Equal(old, current) {
		return errors.New("runtime membership changed while draining")
	}
	latest, err := p.Client.Latest(ctx)
	if err != nil {
		return err
	}
	if latest.StateDigest != ev.StateDigest || latest.Status != contract.StatusReady || latest.LockVersion == nil || *latest.LockVersion != *ev.LockVersion {
		return errors.New("target changed while draining")
	}
	// resourceVersion guards scale, template and generation changes.
	if err := ctx.Err(); err != nil {
		return err
	}
	for _, pod := range old {
		ack, err := p.drainRequest(ctx, pod.address, owner, "seal")
		if err != nil {
			return err
		}
		if *ack.Busy {
			return errors.New("runtime became busy before rollout")
		}
	}
	return ctx.Err()
}

func (p *LockPoller) watchReplacement(ctx context.Context, dep *appsv1.Deployment, old map[types.UID]replica, owner string, serving func(context.Context) error) error {
	if len(old) == 0 {
		return nil
	}
	deadline, cancel := context.WithTimeout(ctx, p.cfg.DrainTimeout)
	defer cancel()
	for {
		if err := serving(deadline); err != nil {
			return err
		}
		var current appsv1.Deployment
		if err := p.kube.Get(deadline, client.ObjectKeyFromObject(dep), &current); err != nil {
			return err
		}
		if current.UID != dep.UID || current.Generation != dep.Generation {
			return errors.New("rollout interrupted by deployment mutation")
		}
		var listed corev1.PodList
		sel, _ := metav1.LabelSelectorAsSelector(dep.Spec.Selector)
		if err := p.kube.List(deadline, &listed, client.InNamespace(dep.Namespace), client.MatchingLabelsSelector{Selector: sel}); err != nil {
			return err
		}
		live := make(map[types.UID]string)
		for _, row := range listed.Items {
			if row.DeletionTimestamp == nil {
				live[row.UID] = net.JoinHostPort(row.Status.PodIP, "8092")
			}
		}
		for uid, pod := range old {
			if live[uid] != pod.address {
				delete(old, uid)
				continue
			}
			if _, err := p.drainRequest(deadline, pod.address, owner, "hold"); err != nil {
				p.log.Warn("old replica drain refresh failed", "error", err)
			}
		}
		if len(old) == 0 && current.Status.ObservedGeneration >= dep.Generation && current.Status.AvailableReplicas == *dep.Spec.Replicas && current.Status.UpdatedReplicas == *dep.Spec.Replicas {
			return nil
		}
		select {
		case <-deadline.Done():
			return deadline.Err()
		case <-time.After(2 * time.Second):
		}
	}
}
