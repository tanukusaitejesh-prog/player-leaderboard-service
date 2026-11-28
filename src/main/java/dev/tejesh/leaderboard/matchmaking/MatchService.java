package dev.tejesh.leaderboard.matchmaking;

import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Match;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.MatchPlayer;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.MatchStatus;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.RatingEntry;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Stats;
import dev.tejesh.leaderboard.web.ConflictException;
import dev.tejesh.leaderboard.web.NotFoundException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Match results from game servers, and the rating updates they cause. */
@Service
public class MatchService {

  private final MatchmakingStore store;
  private final Counter completed;
  private final Counter interrupted;

  public MatchService(MatchmakingStore store, MeterRegistry registry) {
    this.store = store;
    this.completed = registry.counter("matchmaking.matches.completed");
    this.interrupted = registry.counter("matchmaking.matches.interrupted");
  }

  public Match get(UUID id) {
    return store
        .findMatch(id)
        .orElseThrow(() -> new NotFoundException("Match " + id + " not found"));
  }

  public List<MatchPlayer> players(UUID matchId) {
    return store.matchPlayers(matchId);
  }

  /**
   * Records the winner and updates every player's rating in one transaction. A repeated report for
   * a completed match is a no-op, so the game server can retry safely.
   */
  @Transactional
  public Match complete(UUID id, int winningTeam) {
    Match match =
        store.lockMatch(id).orElseThrow(() -> new NotFoundException("Match " + id + " not found"));
    if (match.status() == MatchStatus.COMPLETED) {
      return match;
    }
    if (match.status() != MatchStatus.ACTIVE) {
      throw new ConflictException("Match " + id + " is " + match.status());
    }

    List<MatchPlayer> roster = store.matchPlayers(id);
    Map<UUID, Double> ratings =
        store.lockRatings(roster.stream().map(MatchPlayer::playerId).collect(Collectors.toList()));
    double delta =
        Elo.team0Delta(average(roster, ratings, 0), average(roster, ratings, 1), winningTeam);
    for (MatchPlayer p : roster) {
      double current = ratings.getOrDefault(p.playerId(), p.rating());
      store.updateRating(p.playerId(), current + (p.team() == 0 ? delta : -delta));
    }
    store.markCompleted(id, winningTeam);
    completed.increment();
    return store.findMatch(id).orElseThrow();
  }

  /**
   * The server died or was stopped mid-match. Nobody's rating changes. Idempotent; a match that
   * already ended another way stays as it is.
   */
  @Transactional
  public Match interrupt(UUID id) {
    Match match =
        store.lockMatch(id).orElseThrow(() -> new NotFoundException("Match " + id + " not found"));
    switch (match.status()) {
      case INTERRUPTED -> {
        return match;
      }
      case ACTIVE, ALLOCATING -> {
        store.markEnded(id, MatchStatus.INTERRUPTED);
        interrupted.increment();
        return store.findMatch(id).orElseThrow();
      }
      default -> throw new ConflictException("Match " + id + " is " + match.status());
    }
  }

  public Stats stats(Instant since) {
    return store.stats(since);
  }

  public List<RatingEntry> topRatings(int limit) {
    return store.topRatings(limit);
  }

  private static double average(List<MatchPlayer> roster, Map<UUID, Double> ratings, int team) {
    return roster.stream()
        .filter(p -> p.team() == team)
        .mapToDouble(p -> ratings.getOrDefault(p.playerId(), p.rating()))
        .average()
        .orElse(1500);
  }
}
