package dev.tejesh.leaderboard.matchmaking.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record MatchResultRequest(@NotNull @Min(0) @Max(1) Integer winningTeam) {}
