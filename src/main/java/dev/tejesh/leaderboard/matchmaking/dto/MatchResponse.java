package dev.tejesh.leaderboard.matchmaking.dto;

import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Match;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.MatchPlayer;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record MatchResponse(
    UUID id,
    String region,
    String status,
    double ratingSpread,
    Server server,
    List<MatchPlayer> players,
    Integer winningTeam,
    Instant createdAt,
    Instant startedAt,
    Instant endedAt) {

  public record Server(String name, String address, String build) {}

  public static MatchResponse from(Match m, List<MatchPlayer> players) {
    Server server =
        m.serverName() == null
            ? null
            : new Server(m.serverName(), m.serverAddress(), m.serverBuild());
    return new MatchResponse(
        m.id(),
        m.region(),
        m.status().name(),
        m.ratingSpread(),
        server,
        players,
        m.winningTeam(),
        m.createdAt(),
        m.startedAt(),
        m.endedAt());
  }
}
