package controller

import (
	"context"
	"strconv"
	"strings"

	corev1 "k8s.io/api/core/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/controller/controllerutil"
	"sigs.k8s.io/controller-runtime/pkg/log"

	gamesv1 "github.com/tanukusaitejesh-prog/player-leaderboard-service/fleet/api/v1alpha1"
)

// GameServerReconciler runs one pod per GameServer and keeps the GameServer's state in step with
// it: Creating until the pod is ready, Shutdown once it exits, and the state label on the pod so
// the PodDisruptionBudget can protect allocated servers.
type GameServerReconciler struct {
	client.Client
	Scheme *runtime.Scheme
}

func (r *GameServerReconciler) Reconcile(ctx context.Context, req ctrl.Request) (ctrl.Result, error) {
	logger := log.FromContext(ctx)

	var gs gamesv1.GameServer
	if err := r.Get(ctx, req.NamespacedName, &gs); err != nil {
		return ctrl.Result{}, client.IgnoreNotFound(err)
	}
	if !gs.DeletionTimestamp.IsZero() {
		return ctrl.Result{}, nil // the pod is garbage-collected through its owner reference
	}

	state := gs.Status.State
	if state == gamesv1.StateShutdown || state == gamesv1.StateError {
		logger.Info("removing finished game server", "state", state, "reason", gs.Status.Reason)
		return ctrl.Result{}, client.IgnoreNotFound(r.Delete(ctx, &gs))
	}

	var pod corev1.Pod
	err := r.Get(ctx, req.NamespacedName, &pod)
	switch {
	case apierrors.IsNotFound(err):
		if state == "" || state == gamesv1.StateCreating {
			if err := r.Create(ctx, r.newPod(&gs)); err != nil && !apierrors.IsAlreadyExists(err) {
				return ctrl.Result{}, err
			}
			return r.setStatus(ctx, &gs, func(s *gamesv1.GameServerStatus) { s.State = gamesv1.StateCreating })
		}
		// A Ready or Allocated server whose pod is gone has nothing left to run on.
		return r.setStatus(ctx, &gs, func(s *gamesv1.GameServerStatus) {
			s.State, s.Reason = gamesv1.StateShutdown, "pod disappeared"
		})
	case err != nil:
		return ctrl.Result{}, err
	}

	if pod.Status.Phase == corev1.PodSucceeded || pod.Status.Phase == corev1.PodFailed {
		return r.setStatus(ctx, &gs, func(s *gamesv1.GameServerStatus) {
			s.State, s.Reason = gamesv1.StateShutdown, "server exited ("+string(pod.Status.Phase)+")"
		})
	}

	// Record the node as soon as the pod is scheduled, so a server still starting on a node that
	// gets cordoned is moved off it too.
	if (state == "" || state == gamesv1.StateCreating) && pod.Spec.NodeName != "" && gs.Status.NodeName != pod.Spec.NodeName && !podReady(&pod) {
		return r.setStatus(ctx, &gs, func(s *gamesv1.GameServerStatus) { s.NodeName = pod.Spec.NodeName })
	}

	if (state == "" || state == gamesv1.StateCreating) && podReady(&pod) && pod.Status.PodIP != "" {
		return r.setStatus(ctx, &gs, func(s *gamesv1.GameServerStatus) {
			s.State = gamesv1.StateReady
			s.Address = pod.Status.PodIP
			s.Port = gs.Spec.Port
			s.NodeName = pod.Spec.NodeName
		})
	}

	// Mirror the state on the pod, for kubectl and dashboards. Eviction protection does not depend
	// on it: the PDB in deploy/k8s/fleet covers every game-server pod, because a label written
	// after the allocation leaves a window in which a drain can evict a server that just got a
	// match (CI caught exactly that: 1 interrupted match in a 35-match drain).
	if want := strings.ToLower(string(state)); state != "" && pod.Labels[gamesv1.LabelState] != want {
		patch := client.MergeFrom(pod.DeepCopy())
		pod.Labels[gamesv1.LabelState] = want
		if err := r.Patch(ctx, &pod, patch); err != nil && !apierrors.IsNotFound(err) {
			return ctrl.Result{}, err
		}
	}
	return ctrl.Result{}, nil
}

func (r *GameServerReconciler) setStatus(ctx context.Context, gs *gamesv1.GameServer, mutate func(*gamesv1.GameServerStatus)) (ctrl.Result, error) {
	before := gs.Status
	mutate(&gs.Status)
	if gs.Status == before {
		return ctrl.Result{}, nil
	}
	if err := r.Status().Update(ctx, gs); err != nil {
		if apierrors.IsConflict(err) || apierrors.IsNotFound(err) {
			return ctrl.Result{Requeue: true}, nil // the allocator or a delete won the race; re-read
		}
		return ctrl.Result{}, err
	}
	return ctrl.Result{}, nil
}

func (r *GameServerReconciler) newPod(gs *gamesv1.GameServer) *corev1.Pod {
	t := gs.Spec.Template.DeepCopy()
	labels := map[string]string{}
	for k, v := range t.Labels {
		labels[k] = v
	}
	labels[gamesv1.LabelGameServer] = gs.Name
	labels[gamesv1.LabelState] = strings.ToLower(string(gamesv1.StateCreating))
	for _, k := range []string{gamesv1.LabelFleet, gamesv1.LabelTemplateHash} {
		if v, ok := gs.Labels[k]; ok {
			labels[k] = v
		}
	}
	pod := &corev1.Pod{
		ObjectMeta: metav1.ObjectMeta{
			Name:        gs.Name,
			Namespace:   gs.Namespace,
			Labels:      labels,
			Annotations: t.Annotations,
		},
		Spec: t.Spec,
	}
	// One match per process: when the server exits, the GameServer is finished, not restarted.
	pod.Spec.RestartPolicy = corev1.RestartPolicyNever
	pod.Spec.EnableServiceLinks = boolPtr(false)
	for i := range pod.Spec.Containers {
		pod.Spec.Containers[i].Env = append(pod.Spec.Containers[i].Env,
			corev1.EnvVar{Name: "GAMESERVER_NAME", Value: gs.Name},
			corev1.EnvVar{Name: "GAMESERVER_PORT", Value: strconv.Itoa(int(gs.Spec.Port))},
			corev1.EnvVar{Name: "GAMESERVER_BUILD", Value: gs.Labels[gamesv1.LabelTemplateHash]},
		)
	}
	_ = controllerutil.SetControllerReference(gs, pod, r.Scheme)
	return pod
}

func podReady(pod *corev1.Pod) bool {
	for _, c := range pod.Status.Conditions {
		if c.Type == corev1.PodReady {
			return c.Status == corev1.ConditionTrue
		}
	}
	return false
}

func boolPtr(b bool) *bool { return &b }

// SetupWithManager registers the controller.
func (r *GameServerReconciler) SetupWithManager(mgr ctrl.Manager) error {
	return ctrl.NewControllerManagedBy(mgr).
		For(&gamesv1.GameServer{}).
		Owns(&corev1.Pod{}).
		Complete(r)
}
