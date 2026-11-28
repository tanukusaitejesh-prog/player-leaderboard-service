package dev.tejesh.leaderboard.matchmaking.dto;

import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Ticket;
import java.time.Instant;
import java.util.UUID;

public record TicketResponse(
    UUID id,
    UUID playerId,
    String region,
    String status,
    double rating,
    UUID matchId,
    Integer team,
    Instant createdAt,
    Instant matchedAt) {

  public static TicketResponse from(Ticket t) {
    return new TicketResponse(
        t.id(),
        t.playerId(),
        t.region(),
        t.status(),
        t.rating(),
        t.matchId(),
        t.team(),
        t.createdAt(),
        t.matchedAt());
  }
}
