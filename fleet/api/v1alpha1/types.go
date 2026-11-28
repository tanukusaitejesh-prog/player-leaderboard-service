// Package v1alpha1 defines the Fleet and GameServer custom resources.
//
// A GameServer is one dedicated server process (one pod) that hosts one match and then exits.
// A Fleet keeps a pool of GameServers: it replaces finished ones, scales the pool to keep a buffer
// of Ready servers, and rolls out new server builds without deleting a server that is hosting a
// match.
package v1alpha1

import (
	corev1 "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

// GameServerState is the lifecycle state of a GameServer.
//
//	Creating -> Ready -> Allocated -> Shutdown
//	    \________\__________\-------> Error
type GameServerState string

const (
	// StateCreating means the pod exists but is not ready to accept a match yet.
	StateCreating GameServerState = "Creating"
	// StateReady means the server is idle and can be allocated.
	StateReady GameServerState = "Ready"
	// StateAllocated means a matchmaker owns the server and a match is starting or running.
	// The operator never deletes an Allocated server on its own.
	StateAllocated GameServerState = "Allocated"
	// StateShutdown means the server process exited (normally after its match ended).
	StateShutdown GameServerState = "Shutdown"
	// StateError means the server can't be used (for example, it failed the allocation handshake).
	StateError GameServerState = "Error"
)

// FleetStrategy controls how a Fleet replaces servers when its template changes.
type FleetStrategy string

const (
	// StrategyMatchSafe replaces idle servers only. A server hosting a match keeps running the old
	// build until the match ends.
	StrategyMatchSafe FleetStrategy = "MatchSafe"
	// StrategyReplace behaves like a Deployment rolling update: outdated servers are deleted as new
	// ones become ready, whether or not they are hosting a match. It exists as a baseline.
	StrategyReplace FleetStrategy = "Replace"
)

const (
	// LabelFleet is set on every GameServer and pod that belongs to a Fleet.
	LabelFleet = "games.tejesh.dev/fleet"
	// LabelGameServer is set on a GameServer's pod.
	LabelGameServer = "games.tejesh.dev/gameserver"
	// LabelTemplateHash identifies which version of the Fleet template a server was built from.
	LabelTemplateHash = "games.tejesh.dev/template-hash"
	// LabelState mirrors the GameServer state on its pod, so a PodDisruptionBudget can protect
	// allocated servers from eviction (node drains, cluster upgrades).
	LabelState = "games.tejesh.dev/state"
)

// GameServerSpec describes the pod that runs one game server.
type GameServerSpec struct {
	// Port is the container port the server's control API listens on.
	Port int32 `json:"port"`
	// Template is the pod template. The operator adds labels and sets restartPolicy to Never.
	Template corev1.PodTemplateSpec `json:"template"`
}

// GameServerStatus is maintained by the operator and the allocator.
type GameServerStatus struct {
	State       GameServerState `json:"state,omitempty"`
	Address     string          `json:"address,omitempty"`
	Port        int32           `json:"port,omitempty"`
	NodeName    string          `json:"nodeName,omitempty"`
	MatchID     string          `json:"matchId,omitempty"`
	AllocatedAt *metav1.Time    `json:"allocatedAt,omitempty"`
	Reason      string          `json:"reason,omitempty"`
}

// GameServer is one dedicated game server.
type GameServer struct {
	metav1.TypeMeta   `json:",inline"`
	metav1.ObjectMeta `json:"metadata,omitempty"`

	Spec   GameServerSpec   `json:"spec"`
	Status GameServerStatus `json:"status,omitempty"`
}

// GameServerList is a list of GameServers.
type GameServerList struct {
	metav1.TypeMeta `json:",inline"`
	metav1.ListMeta `json:"metadata,omitempty"`
	Items           []GameServer `json:"items"`
}

// GameServerTemplate is the template a Fleet stamps GameServers from.
type GameServerTemplate struct {
	metav1.ObjectMeta `json:"metadata,omitempty"`
	Spec              GameServerSpec `json:"spec"`
}

// FleetScaling keeps a buffer of Ready servers on top of the allocated ones.
type FleetScaling struct {
	// BufferSize is how many Ready servers to keep beyond the allocated ones.
	BufferSize  int32 `json:"bufferSize"`
	MinReplicas int32 `json:"minReplicas"`
	MaxReplicas int32 `json:"maxReplicas"`
}

// FleetSpec is the desired state of a Fleet.
type FleetSpec struct {
	// Replicas is the fixed pool size, used when Scaling is not set.
	Replicas int32 `json:"replicas,omitempty"`
	// Scaling, when set, sizes the pool as allocated + bufferSize, clamped to [min, max].
	Scaling *FleetScaling `json:"scaling,omitempty"`
	// Strategy is MatchSafe (default) or Replace.
	Strategy FleetStrategy `json:"strategy,omitempty"`
	// MaxSurge is how many servers above the desired count may exist during a rollout.
	MaxSurge int32 `json:"maxSurge,omitempty"`
	// Template is the GameServer template.
	Template GameServerTemplate `json:"template"`
}

// FleetStatus is the observed state of a Fleet.
type FleetStatus struct {
	ObservedGeneration int64  `json:"observedGeneration,omitempty"`
	CurrentHash        string `json:"currentHash,omitempty"`
	DesiredReplicas    int32  `json:"desiredReplicas"`
	Replicas           int32  `json:"replicas"`
	ReadyReplicas      int32  `json:"readyReplicas"`
	AllocatedReplicas  int32  `json:"allocatedReplicas"`
	// OutdatedReplicas counts live servers built from an older template.
	OutdatedReplicas int32 `json:"outdatedReplicas"`
}

// Fleet is a pool of GameServers built from one template.
type Fleet struct {
	metav1.TypeMeta   `json:",inline"`
	metav1.ObjectMeta `json:"metadata,omitempty"`

	Spec   FleetSpec   `json:"spec"`
	Status FleetStatus `json:"status,omitempty"`
}

// FleetList is a list of Fleets.
type FleetList struct {
	metav1.TypeMeta `json:",inline"`
	metav1.ListMeta `json:"metadata,omitempty"`
	Items           []Fleet `json:"items"`
}
