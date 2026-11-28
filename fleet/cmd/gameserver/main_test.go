package main

import "testing"

func TestTrueSkillReadsBotSuffixAndFallsBackToRating(t *testing.T) {
	if got := trueSkill(player{Username: "b7_12_s1830", Rating: 1500}); got != 1830 {
		t.Fatalf("got %v", got)
	}
	if got := trueSkill(player{Username: "alice", Rating: 1612}); got != 1612 {
		t.Fatalf("got %v", got)
	}
}

func TestDecideWinnerFollowsEloProbability(t *testing.T) {
	even := []player{
		{Username: "a_s1500", Team: 0}, {Username: "b_s1500", Team: 0},
		{Username: "c_s1500", Team: 1}, {Username: "d_s1500", Team: 1},
	}
	if decideWinner(even, 0.49) != 0 || decideWinner(even, 0.51) != 1 {
		t.Fatal("even teams should split at 0.5")
	}
	// Team 0 is 400 points stronger: it wins with probability 10/11 (about 0.909).
	strong := []player{{Username: "a_s1900", Team: 0}, {Username: "b_s1500", Team: 1}}
	if decideWinner(strong, 0.90) != 0 || decideWinner(strong, 0.92) != 1 {
		t.Fatal("a 400-point edge should win about 91% of the time")
	}
}
