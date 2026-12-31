package app

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"regexp"
	"strings"
	"time"

	appsv1 "k8s.io/api/apps/v1"
	corev1 "k8s.io/api/core/v1"
	discovery "k8s.io/api/discovery/v1"
	"k8s.io/apimachinery/pkg/api/equality"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/util/uuid"
	"sigs.k8s.io/controller-runtime/pkg/client"

	"github.com/CoooderSan/weaver/runtime-operator/operator/internal/contract"
)

const laneLabel = "weaver-runtime.github.io/lane"
const previewVersion = "weaver-runtime.github.io/preview-version"
const retiringPreview = "weaver-runtime.github.io/retiring"
const primarySeal = "weaver-runtime.github.io/primary-seal"
const previewRouted = "weaver-runtime.github.io/preview-routed"
const previewIdentity = "weaver-runtime.github.io/preview-identity"
const primaryLane = "primary"
const previewLane = "preview"

// The compatibility target is independent of the lockfile's build digest.
// Pin it from the serving pool so a leader restart cannot silently establish
// a new baseline using the replacement image.
type rolloutIdentity struct {
	HostStateLineageID   string
	RuntimeReleaseDigest string
	CompositionID        string
	ApprovalDigest       string
	CompositionDigest    string
	CodeArtifactTarget   struct {
		Format, Harness, HarnessVersion, NodeVersion, NodeModuleABI, Platform string
	}
}

var lineageUUID = regexp.MustCompile(`(?i)^[a-f0-9]{8}-[a-f0-9]{4}-[1-5][a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$`)

func (id rolloutIdentity) digest() string {
	target := id.CodeArtifactTarget
	if !lineageUUID.MatchString(id.HostStateLineageID) || !contract.ValidDigest(id.RuntimeReleaseDigest) ||
		!contract.ValidDigest(id.CompositionDigest) || !contract.ValidDigest(id.ApprovalDigest) || id.CompositionID == "" ||
		target.Format != "weaver-node-v1" || target.Harness != "pi-durable" || target.HarnessVersion == "" ||
		target.NodeVersion == "" || target.NodeModuleABI == "" || target.Platform == "" {
		return ""
	}
	data, _ := json.Marshal(id)
	return fmt.Sprintf("sha256:%x", sha256.Sum256(data))
}

type protectedRollout struct {
	*LockPoller
	expectedIdentity string
}

func laneSelector(dep *appsv1.Deployment, lane string) map[string]string {
	labels := maps.Clone(dep.Spec.Selector.MatchLabels)
	labels[laneLabel] = lane
	return labels
}

func (p *LockPoller) route(ctx context.Context, primary *appsv1.Deployment) (*corev1.Service, error) {
	var svc corev1.Service
	if err := p.kube.Get(ctx, client.ObjectKeyFromObject(primary), &svc); err != nil {
		return nil, err
	}
	lane := svc.Spec.Selector[laneLabel]
	if (lane != primaryLane && lane != previewLane) || !maps.Equal(svc.Spec.Selector, laneSelector(primary, lane)) || svc.Spec.PublishNotReadyAddresses {
		return nil, errors.New("protected rollout requires a dedicated lane-aware Service")
	}
	return &svc, nil
}

func (p *LockPoller) switchLane(ctx context.Context, primary *appsv1.Deployment, lane string) error {
	svc, err := p.route(ctx, primary)
	if err != nil || svc.Spec.Selector[laneLabel] == lane {
		return err
	}
	svc.Spec.Selector[laneLabel] = lane
	return p.kube.Update(ctx, svc)
}

func (p *protectedRollout) accepting(ctx context.Context, dep *appsv1.Deployment) (map[types.UID]replica, error) {
	var live appsv1.Deployment
	if err := p.kube.Get(ctx, client.ObjectKeyFromObject(dep), &live); err != nil {
		return nil, err
	}
	if dep.UID != live.UID || dep.Generation != live.Generation || live.DeletionTimestamp != nil ||
		live.Status.ObservedGeneration < live.Generation || live.Spec.Replicas == nil || *live.Spec.Replicas < 1 ||
		live.Status.AvailableReplicas != *live.Spec.Replicas || live.Status.UpdatedReplicas != *live.Spec.Replicas {
		return nil, errors.New("waiting for stable capacity")
	}
	pods, err := p.replicas(ctx, &live)
	if err != nil {
		return nil, err
	}
	for _, pod := range pods {
		status, err := p.drainRequest(ctx, pod.address, string(uuid.NewUUID()), "status")
		if err != nil {
			return nil, err
		}
		identity := status.rolloutIdentity.digest()
		if identity == "" {
			return nil, errors.New("incomplete host rollout identity")
		}
		if p.expectedIdentity == "" && live.Spec.Selector.MatchLabels[laneLabel] == primaryLane {
			p.expectedIdentity = identity
		}
		if identity != p.expectedIdentity {
			return nil, errors.New("host rollout identity differs from serving pool")
		}
	}
	return pods, nil
}

// Do not place a barrier on old replicas until endpoints route exclusively to
// the accepting replacement. Ready alone does not imply Host admission.
func (p *protectedRollout) serving(ctx context.Context, primary, target *appsv1.Deployment) error {
	pods, err := p.accepting(ctx, target)
	if err != nil {
		return err
	}
	svc, err := p.route(ctx, primary)
	if err != nil {
		return err
	}
	if svc.Spec.Selector[laneLabel] != target.Spec.Selector.MatchLabels[laneLabel] {
		return errors.New("service target changed")
	}
	var slices discovery.EndpointSliceList
	if err := p.kube.List(ctx, &slices, client.InNamespace(primary.Namespace), client.MatchingLabels{discovery.LabelServiceName: svc.Name}); err != nil {
		return err
	}
	ready := false
	for _, slice := range slices.Items {
		if !metav1.IsControlledBy(&slice, svc) {
			return errors.New("unexpected endpoint ownership")
		}
		for _, ep := range slice.Endpoints {
			if ep.Conditions.Ready != nil && !*ep.Conditions.Ready {
				continue
			}
			if ep.TargetRef == nil || pods[ep.TargetRef.UID].name == "" {
				return errors.New("waiting for service cutover")
			}
			ready = true
		}
	}
	if !ready {
		return errors.New("no ready replacement endpoints")
	}
	return nil
}

func (p *LockPoller) waitFor(ctx context.Context, check func(context.Context) error) error {
	deadline, cancel := context.WithTimeout(ctx, p.cfg.DrainTimeout)
	defer cancel()
	for {
		err := check(deadline)
		if err == nil {
			return nil
		}
		select {
		case <-deadline.Done():
			return fmt.Errorf("%s: %w", contract.StatusRollTimeout, err)
		case <-time.After(time.Second):
		}
	}
}

// A deterministic name and controller UID allow reconciliation after re-election.
// The two Deployment selectors never overlap. A stale preview is retired only
// after traffic has returned to a healthy primary.
func (poller *LockPoller) withPreview(ctx context.Context, dep *appsv1.Deployment, ev contract.LockfileEvent) error {
	p := &protectedRollout{LockPoller: poller}
	if dep.Spec.Selector == nil || len(dep.Spec.Selector.MatchLabels) < 2 || len(dep.Spec.Selector.MatchExpressions) > 0 || dep.Spec.Selector.MatchLabels[laneLabel] != primaryLane ||
		dep.Spec.Template.Labels[laneLabel] != primaryLane || dep.Spec.Replicas == nil || dep.UID == "" {
		return errors.New("protected rollout requires a primary lane selector")
	}
	candidate := dep.DeepCopy()
	if !setContainerImage(candidate, p.cfg.RuntimeContainer, *ev.ImageRef) {
		return errors.New("runtime container not found")
	}
	unchanged := true
	for i, c := range dep.Spec.Template.Spec.Containers {
		if c.Image != candidate.Spec.Template.Spec.Containers[i].Image {
			unchanged = false
		}
	}
	svc, err := p.route(ctx, dep)
	if err != nil {
		return err
	}
	var preview appsv1.Deployment
	key := types.NamespacedName{Namespace: dep.Namespace, Name: dep.Name + "-preview"}
	err = p.kube.Get(ctx, key, &preview)
	exists := err == nil
	if !exists && !apierrors.IsNotFound(err) {
		return err
	}
	if exists && (!metav1.IsControlledBy(&preview, dep) || preview.Spec.Selector == nil ||
		!maps.Equal(preview.Spec.Selector.MatchLabels, laneSelector(dep, previewLane)) || preview.Annotations[previewVersion] == "" || preview.DeletionTimestamp != nil) {
		return errors.New("foreign or deleting preview deployment")
	}
	if exists {
		p.expectedIdentity = preview.Annotations[previewIdentity]
		if !contract.ValidDigest(p.expectedIdentity) {
			return errors.New("missing primary identity on preview")
		}
	}
	if svc.Spec.Selector[laneLabel] == previewLane && !exists {
		return errors.New("preview route has no deployment")
	}
	if *dep.Spec.Replicas == 0 {
		if exists {
			return errors.New("scale changed while preview exists")
		}
		if unchanged {
			return nil
		}
		if err := p.prepareRollout(ctx, candidate, ev, nil, ""); err != nil {
			return err
		}
		return p.kube.Update(ctx, candidate)
	}
	version := fmt.Sprintf("%d/%s", *ev.LockVersion, ev.StateDigest)
	if exists && (preview.Labels[retiringPreview] != "" || unchanged || preview.Annotations[previewVersion] != version || strings.HasPrefix(dep.Labels[primarySeal], "recover-")) {
		if preview.Annotations[previewRouted] == "" && svc.Spec.Selector[laneLabel] == primaryLane && p.noPreviewPods(ctx, &preview) {
			return errors.Join(errors.New("retiring unused preview"), p.deletePreview(ctx, &preview))
		}
		if err := p.retirePreview(ctx, dep, &preview); err != nil {
			return err
		}
		if !unchanged {
			return errors.New("retired stale preview; retry latest target")
		}
		return nil
	}
	if unchanged {
		return nil
	}
	if !exists {
		if _, err := p.accepting(ctx, dep); err != nil {
			return err
		}
		ref := metav1.NewControllerRef(dep, appsv1.SchemeGroupVersion.WithKind("Deployment"))
		ref.BlockOwnerDeletion = nil
		preview = appsv1.Deployment{ObjectMeta: metav1.ObjectMeta{Name: key.Name, Namespace: key.Namespace,
			Annotations:     map[string]string{previewVersion: version, previewIdentity: p.expectedIdentity},
			OwnerReferences: []metav1.OwnerReference{*ref}},
			Spec: *candidate.Spec.DeepCopy()}
		preview.Spec.Selector.MatchLabels[laneLabel] = previewLane
		preview.Spec.Template.Labels[laneLabel] = previewLane
		if err := p.kube.Create(ctx, &preview); err != nil {
			return err
		}
	}
	if !previewMatches(candidate, &preview) {
		return errors.New("preview template mismatch")
	}
	if err := p.waitFor(ctx, func(ctx context.Context) error { _, err := p.accepting(ctx, &preview); return err }); err != nil {
		if svc.Spec.Selector[laneLabel] == previewLane {
			if _, check := p.accepting(ctx, dep); check == nil {
				return errors.Join(err, p.switchLane(ctx, dep, primaryLane))
			}
		}
		if preview.Annotations[previewRouted] == "" && svc.Spec.Selector[laneLabel] == primaryLane && p.noPreviewPods(ctx, &preview) {
			return errors.Join(err, p.deletePreview(ctx, &preview))
		}
		return err
	}
	// Persist before opening the route so recovery never deletes a serving preview as unused.
	if preview.Annotations[previewRouted] == "" {
		// Status updates during scheduling advance resourceVersion.
		var current appsv1.Deployment
		if err := p.kube.Get(ctx, key, &current); err != nil {
			return err
		}
		if current.UID != preview.UID || current.Generation != preview.Generation || current.DeletionTimestamp != nil {
			return errors.New("preview changed before cutover")
		}
		preview = current
		preview.Annotations[previewRouted] = "true"
		if err := p.kube.Update(ctx, &preview); err != nil {
			return err
		}
	}
	if err := p.waitFor(ctx, func(ctx context.Context) error { _, err := p.accepting(ctx, &preview); return err }); err != nil {
		return err
	}
	latest, err := p.Client.Latest(ctx)
	if err != nil {
		return err
	}
	if latest.StateDigest != ev.StateDigest || latest.Status != contract.StatusReady || latest.LockVersion == nil || *latest.LockVersion != *ev.LockVersion {
		return errors.New("stale target before service cutover")
	}
	var primary appsv1.Deployment
	if err := p.kube.Get(ctx, client.ObjectKeyFromObject(dep), &primary); err != nil {
		return err
	}
	if primary.UID != dep.UID || primary.Generation != dep.Generation || primary.DeletionTimestamp != nil {
		return errors.New("primary changed before cutover")
	}
	if svc.Spec.Selector[laneLabel] == primaryLane {
		if _, err := p.accepting(ctx, dep); err != nil {
			return err
		}
	}

	if err := p.switchLane(ctx, dep, previewLane); err != nil {
		return err
	}
	serving := func(ctx context.Context) error { return p.serving(ctx, dep, &preview) }
	if err := p.waitFor(ctx, serving); err != nil {
		if _, check := p.accepting(ctx, dep); check == nil {
			return errors.Join(err, p.switchLane(ctx, dep, primaryLane))
		}
		return err
	}
	// A metadata label leaves the Pod template and Deployment generation intact.
	// The image update consumes the marker atomically with the resourceVersion.
	marker := fmt.Sprintf("%s-%d", preview.UID, primary.Generation)
	if existing := primary.Labels[primarySeal]; existing != "" && existing != marker {
		return errors.New("another primary seal is active")
	}
	if primary.Labels == nil {
		primary.Labels = map[string]string{}
	}
	primary.Labels[primarySeal] = marker
	if err := p.kube.Update(ctx, &primary); err != nil {
		return err
	}
	candidate.ResourceVersion = primary.ResourceVersion
	candidate.Labels = maps.Clone(primary.Labels)
	delete(candidate.Labels, primarySeal)
	// A successor can resume a sealed drain using the same preview UID.
	if err := p.replacePrimary(ctx, *candidate, ev, string(preview.UID), serving); err != nil {
		if errors.Is(err, errPrimaryPending) {
			return err
		}
		if _, check := p.accepting(ctx, dep); check == nil {
			return errors.Join(err, p.switchLane(ctx, dep, primaryLane))
		}
		return err
	}
	var fresh appsv1.Deployment
	if err := p.kube.Get(ctx, client.ObjectKeyFromObject(dep), &fresh); err != nil {
		return err
	}
	if fresh.UID != dep.UID {
		return errors.New("primary replaced")
	}
	return p.retirePreview(ctx, &fresh, &preview)
}

// recoverPreview 在换主或空闲时收回遗留流量；ctx 随领导权取消，安全完成或无需处理返回 nil，否则返回错误供重试
func (poller *LockPoller) recoverPreview(ctx context.Context) error {
	if poller.Server == nil || poller.cfg.DrainToken == "" {
		return nil
	}
	p := &protectedRollout{LockPoller: poller}
	var dep, preview appsv1.Deployment
	key := types.NamespacedName{Namespace: p.cfg.Namespace, Name: p.cfg.RuntimeDeployment}
	if err := p.kube.Get(ctx, key, &dep); err != nil {
		return err
	}
	if dep.Spec.Selector == nil || len(dep.Spec.Selector.MatchLabels) < 2 || len(dep.Spec.Selector.MatchExpressions) != 0 ||
		dep.Spec.Selector.MatchLabels[laneLabel] != primaryLane || dep.Spec.Template.Labels[laneLabel] != primaryLane || dep.UID == "" {
		return errors.New("invalid primary lane")
	}
	svc, err := p.route(ctx, &dep)
	if err != nil {
		return err
	}
	key.Name += "-preview"
	if err := p.kube.Get(ctx, key, &preview); err != nil {
		if !apierrors.IsNotFound(err) {
			return err
		}
		if svc.Spec.Selector[laneLabel] == primaryLane {
			return nil
		}
		// 预览已消失时仍需确认主池全部副本健康且身份一致
		if _, err := p.accepting(ctx, &dep); err != nil {
			return err
		}
		return p.switchLane(ctx, &dep, primaryLane)
	}
	// 不接管同名外部资源，且必须沿用切流前记录的主池身份
	p.expectedIdentity = preview.Annotations[previewIdentity]
	if !metav1.IsControlledBy(&preview, &dep) || preview.Spec.Selector == nil ||
		!maps.Equal(preview.Spec.Selector.MatchLabels, laneSelector(&dep, previewLane)) ||
		len(preview.Spec.Selector.MatchExpressions) != 0 || preview.DeletionTimestamp != nil ||
		preview.Annotations[previewVersion] == "" || !contract.ValidDigest(p.expectedIdentity) {
		return errors.New("invalid preview during recovery")
	}
	if svc.Spec.Selector[laneLabel] == primaryLane && preview.Annotations[previewRouted] == "" && p.noPreviewPods(ctx, &preview) {
		return p.deletePreview(ctx, &preview)
	}
	return p.retirePreview(ctx, &dep, &preview)
}

func (p *protectedRollout) retirePreview(ctx context.Context, dep, preview *appsv1.Deployment) error {
	if phase := dep.Labels[primarySeal]; phase != "" {
		marker := fmt.Sprintf("%s-%d", preview.UID, dep.Generation)
		if dep.DeletionTimestamp != nil || preview.UID == "" || (phase != marker && phase != "recover-"+marker) {
			return errors.New("primary seal identity changed")
		}
		// CAS invalidates every outstanding image update using the sealed version.
		// If the image update won, this conflicts and we never release its old Pods.
		if phase == marker {
			dep.Labels[primarySeal] = "recover-" + marker
			if err := p.kube.Update(ctx, dep); err != nil {
				return err
			}
		}
		pods, err := p.replicas(ctx, dep)
		if err != nil {
			return err
		}
		p.releaseBarrier(pods, string(preview.UID))
		if _, err := p.accepting(ctx, dep); err != nil {
			return err
		}
		delete(dep.Labels, primarySeal)
		if err := p.kube.Update(ctx, dep); err != nil {
			return err
		}
	}
	if _, err := p.accepting(ctx, dep); err != nil {
		return err
	}
	if err := p.switchLane(ctx, dep, primaryLane); err != nil {
		return err
	}
	serving := func(ctx context.Context) error { return p.serving(ctx, dep, dep) }
	if err := p.waitFor(ctx, serving); err != nil {
		return err
	}
	pods, err := p.replicas(ctx, preview)
	if err != nil {
		return err
	}
	owner := string(preview.UID)
	if owner == "" {
		return errors.New("missing preview UID")
	}
	retiring := preview.Labels[retiringPreview] != ""
	if retiring && preview.Labels[retiringPreview] != owner {
		return errors.New("foreign preview retirement")
	}
	defer func() {
		if !retiring {
			p.releaseBarrier(pods, owner)
		}
	}()
	return p.waitFor(ctx, func(ctx context.Context) error {
		// Keep the final membership check and deletion inside the hold lease.
		round, cancel := context.WithTimeout(ctx, 30*time.Second)
		defer cancel()
		if err := serving(round); err != nil {
			return err
		}
		current, err := p.replicas(round, preview)
		if err != nil || !maps.Equal(pods, current) {
			return errors.New("preview changed before drain")
		}
		idle, err := p.quiesce(round, pods, owner)
		if err != nil {
			return err
		}
		if !idle {
			return errors.New("preview has active work")
		}
		current, err = p.replicas(round, preview)
		if err != nil || !maps.Equal(pods, current) {
			return errors.New("preview changed during drain")
		}
		if err := serving(round); err != nil {
			return err
		}
		// Once retirement is recorded no retry or successor may reopen these Pods.
		if !retiring {
			if preview.Labels == nil {
				preview.Labels = map[string]string{}
			}
			preview.Labels[retiringPreview] = owner
			if err := p.kube.Update(round, preview); err != nil {
				return err
			}
			retiring = true
		}
		for _, pod := range pods {
			ack, err := p.drainRequest(round, pod.address, owner, "seal")
			if err != nil {
				return err
			}
			if *ack.Busy {
				return errors.New("preview became busy before deletion")
			}
		}
		current, err = p.replicas(round, preview)
		if err != nil || !maps.Equal(pods, current) {
			return errors.New("preview changed after seal")
		}
		if err := serving(round); err != nil {
			return err
		}
		return p.deletePreview(round, preview)
	})
}

// Even before Service cutover a Host can start work during journal recovery.
// Never discard a live preview without a successful drain.
func (p *LockPoller) noPreviewPods(ctx context.Context, preview *appsv1.Deployment) bool {
	var pods corev1.PodList
	return p.kube.List(ctx, &pods, client.InNamespace(preview.Namespace), client.MatchingLabels(preview.Spec.Selector.MatchLabels)) == nil && len(pods.Items) == 0
}

func (p *LockPoller) deletePreview(ctx context.Context, preview *appsv1.Deployment) error {
	var live appsv1.Deployment
	if err := p.kube.Get(ctx, client.ObjectKeyFromObject(preview), &live); err != nil {
		return err
	}
	if live.Labels[retiringPreview] != preview.Labels[retiringPreview] || live.UID != preview.UID || live.Generation != preview.Generation || live.Annotations[previewRouted] != preview.Annotations[previewRouted] {
		return errors.New("preview changed during cleanup")
	}
	err := p.kube.Delete(ctx, preview, client.Preconditions{UID: &live.UID, ResourceVersion: &live.ResourceVersion}, client.PropagationPolicy(metav1.DeletePropagationForeground))
	if err == nil {
		return nil
	}
	var after appsv1.Deployment
	check := p.kube.Get(ctx, client.ObjectKeyFromObject(preview), &after)
	if apierrors.IsNotFound(check) || (check == nil && after.UID == preview.UID && after.DeletionTimestamp != nil) {
		return nil
	}
	return errors.Join(err, check)
}

func previewMatches(candidate, preview *appsv1.Deployment) bool {
	desired := candidate.Spec.Template.DeepCopy()
	desired.Labels[laneLabel] = previewLane
	return equality.Semantic.DeepEqual(*desired, preview.Spec.Template)
}
