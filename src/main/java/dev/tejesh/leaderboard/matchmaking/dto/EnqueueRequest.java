package dev.tejesh.leaderboard.matchmaking.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;

public record EnqueueRequest(
    @NotNull UUID playerId, @NotNull @Pattern(regexp = "^[a-z]{2,16}$") String region) {}
