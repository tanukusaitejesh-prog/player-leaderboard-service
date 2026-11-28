package allocator

import (
	"testing"

	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"

	gamesv1 "github.com/tanukusaitejesh-prog/player-leaderboard-service/fleet/api/v1alpha1"
)

func gs(name, node, hash string, state gamesv1.GameServerState) gamesv1.GameServer {
	return gamesv1.GameServer{
		ObjectMeta: metav1.ObjectMeta{Name: name, Labels: map[string]string{gamesv1.LabelTemplateHash: hash}},
		Status:     gamesv1.GameServerStatus{State: state, NodeName: node},
	}
}

func names(items []gamesv1.GameServer) []string {
	out := make([]string, len(items))
	for i, g := range items {
		out[i] = g.Name
	}
	return out
}

func TestRankSkipsCordonedNodesEvenWhenTheyAreTheBusiest(t *testing.T) {
	items := []gamesv1.GameServer{
		gs("busy-a1", "n1", "v2", gamesv1.StateAllocated),
		gs("busy-a2", "n1", "v2", gamesv1.StateAllocated),
		gs("busy-r", "n1", "v2", gamesv1.StateReady),
		gs("quiet-r", "n2", "v2", gamesv1.StateReady),
	}
	if got := names(rank(items, "v2", nil)); got[0] != "busy-r" {
		t.Fatalf("without a cordon, packing should prefer the busy node: %v", got)
	}
	got := names(rank(items, "v2", map[string]bool{"n1": true}))
	if len(got) != 1 || got[0] != "quiet-r" {
		t.Fatalf("with n1 cordoned, only quiet-r is allocatable, got %v", got)
	}
}

func TestRankPrefersTheCurrentBuildAndSkipsNonReady(t *testing.T) {
	items := []gamesv1.GameServer{
		gs("old", "n1", "v1", gamesv1.StateReady),
		gs("new", "n2", "v2", gamesv1.StateReady),
		gs("starting", "n2", "v2", gamesv1.StateCreating),
	}
	got := names(rank(items, "v2", nil))
	if len(got) != 2 || got[0] != "new" || got[1] != "old" {
		t.Fatalf("got %v", got)
	}
}
