package controller

import (
	"context"
	"encoding/json"
	"fmt"
	"hash/fnv"
	"time"

	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/controller/controllerutil"
	"sigs.k8s.io/controller-runtime/pkg/log"

	gamesv1 "github.com/tanukusaitejesh-prog/player-leaderboard-service/fleet/api/v1alpha1"
)

// FleetReconciler keeps a Fleet's GameServers at the desired count and rolls out template changes.
type FleetReconciler struct {
	client.Client
	// Reader reads straight from the API server. The informer cache can lag a create by a few
	// milliseconds, and planning from a stale list makes the controller create servers twice.
	Reader client.Reader
	Scheme *runtime.Scheme
}

// TemplateHash identifies a version of the Fleet's GameServer template.
func TemplateHash(t gamesv1.GameServerTemplate) string {
	b, _ := json.Marshal(t)
	h := fnv.New32a()
	_, _ = h.Write(b)
	return fmt.Sprintf("%08x", h.Sum32())
}

func (r *FleetReconciler) Reconcile(ctx context.Context, req ctrl.Request) (ctrl.Result, error) {
	logger := log.FromContext(ctx)

	var fleet gamesv1.Fleet
	if err := r.Get(ctx, req.NamespacedName, &fleet); err != nil {
		return ctrl.Result{}, client.IgnoreNotFound(err)
	}
	if !fleet.DeletionTimestamp.IsZero() {
		return ctrl.Result{}, nil
	}

	hash := TemplateHash(fleet.Spec.Template)
	var list gamesv1.GameServerList
	if err := r.Reader.List(ctx, &list, client.InNamespace(fleet.Namespace),
		client.MatchingLabels{gamesv1.LabelFleet: fleet.Name}); err != nil {
		return ctrl.Result{}, err
	}

	var infos []serverInfo
	status := gamesv1.FleetStatus{ObservedGeneration: fleet.Generation, CurrentHash: hash}
	for i := range list.Items {
		gs := &list.Items[i]
		if !gs.DeletionTimestamp.IsZero() {
			continue
		}
		state := gs.Status.State
		if state == "" {
			state = gamesv1.StateCreating
		}
		if state == gamesv1.StateShutdown || state == gamesv1.StateError {
			continue // the GameServer controller deletes these
		}
		current := gs.Labels[gamesv1.LabelTemplateHash] == hash
		infos = append(infos, serverInfo{
			Name: gs.Name, ResourceVersion: gs.ResourceVersion, Current: current,
			State: state, Created: gs.CreationTimestamp.Time,
		})
		status.Replicas++
		switch state {
		case gamesv1.StateReady:
			status.ReadyReplicas++
		case gamesv1.StateAllocated:
			status.AllocatedReplicas++
		}
		if !current {
			status.OutdatedReplicas++
		}
	}

	strategy := fleet.Spec.Strategy
	if strategy == "" {
		strategy = gamesv1.StrategyMatchSafe
	}
	desired := desiredReplicas(fleet.Spec, int(status.AllocatedReplicas))
	status.DesiredReplicas = int32(desired)
	plan := planFleet(infos, desired, strategy, int(fleet.Spec.MaxSurge))

	conflicts := 0
	for _, d := range plan.Delete {
		rv := d.ResourceVersion
		gs := &gamesv1.GameServer{ObjectMeta: metav1.ObjectMeta{Name: d.Name, Namespace: fleet.Namespace}}
		// The precondition makes the delete fail if the allocator handed this server to a match
		// after we listed it, instead of killing the match it just started.
		err := r.Delete(ctx, gs, client.Preconditions{ResourceVersion: &rv})
		switch {
		case apierrors.IsConflict(err):
			conflicts++
		case err != nil && !apierrors.IsNotFound(err):
			return ctrl.Result{}, err
		}
	}
	for i := 0; i < plan.Create; i++ {
		if err := r.Create(ctx, r.newGameServer(&fleet, hash)); err != nil {
			return ctrl.Result{}, err
		}
	}
	if len(plan.Delete) > 0 || plan.Create > 0 {
		logger.Info("reconciled fleet", "desired", desired, "created", plan.Create,
			"deleted", len(plan.Delete)-conflicts, "deleteConflicts", conflicts, "outdated", status.OutdatedReplicas)
	}

	if fleet.Status != status {
		fleet.Status = status
		if err := r.Status().Update(ctx, &fleet); err != nil && !apierrors.IsConflict(err) {
			return ctrl.Result{}, err
		}
	}
	if conflicts > 0 {
		return ctrl.Result{RequeueAfter: 100 * time.Millisecond}, nil
	}
	// Owned GameServers trigger reconciles; the periodic requeue is a safety net.
	return ctrl.Result{RequeueAfter: 10 * time.Second}, nil
}

func (r *FleetReconciler) newGameServer(fleet *gamesv1.Fleet, hash string) *gamesv1.GameServer {
	t := fleet.Spec.Template.DeepCopy()
	labels := map[string]string{}
	for k, v := range t.Labels {
		labels[k] = v
	}
	labels[gamesv1.LabelFleet] = fleet.Name
	labels[gamesv1.LabelTemplateHash] = hash
	gs := &gamesv1.GameServer{
		ObjectMeta: metav1.ObjectMeta{
			GenerateName: fleet.Name + "-",
			Namespace:    fleet.Namespace,
			Labels:       labels,
			Annotations:  t.Annotations,
		},
		Spec: t.Spec,
	}
	_ = controllerutil.SetControllerReference(fleet, gs, r.Scheme)
	return gs
}

// SetupWithManager registers the controller.
func (r *FleetReconciler) SetupWithManager(mgr ctrl.Manager) error {
	return ctrl.NewControllerManagedBy(mgr).
		For(&gamesv1.Fleet{}).
		Owns(&gamesv1.GameServer{}).
		Complete(r)
}
