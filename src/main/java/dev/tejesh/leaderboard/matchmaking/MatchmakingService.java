package dev.tejesh.leaderboard.matchmaking;

import dev.tejesh.leaderboard.matchmaking.MatchFormer.Candidate;
import dev.tejesh.leaderboard.matchmaking.MatchFormer.FormedMatch;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Ticket;
import dev.tejesh.leaderboard.player.PlayerService;
import dev.tejesh.leaderboard.web.ConflictException;
import dev.tejesh.leaderboard.web.NotFoundException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Queues players and turns searching tickets into matches. */
@Service
public class MatchmakingService {

  private final MatchmakingStore store;
  private final PlayerService players;
  private final MatchFormer former;
  private final int batchLimit;
  private final Counter formed;
  private final Timer waits;
  private final DistributionSummary spreads;

  public MatchmakingService(
      MatchmakingStore store,
      PlayerService players,
      MeterRegistry registry,
      @Value("${matchmaking.team-size:2}") int teamSize,
      @Value("${matchmaking.window.base:100}") double baseWindow,
      @Value("${matchmaking.window.widen-per-second:25}") double widenPerSecond,
      @Value("${matchmaking.window.max:600}") double maxWindow,
      @Value("${matchmaking.batch-limit:2000}") int batchLimit) {
    this.store = store;
    this.players = players;
    this.former = new MatchFormer(teamSize, baseWindow, widenPerSecond, maxWindow);
    this.batchLimit = batchLimit;
    this.formed = registry.counter("matchmaking.matches.formed");
    this.waits =
        Timer.builder("matchmaking.ticket.wait").publishPercentileHistogram().register(registry);
    this.spreads =
        DistributionSummary.builder("matchmaking.match.rating.spread")
            .publishPercentileHistogram()
            .register(registry);
  }

  @Transactional
  public Ticket enqueue(UUID playerId, String region) {
    players.get(playerId); // 404 for an unknown player
    double rating = store.ensureRating(playerId);
    try {
      return store.insertTicket(UUID.randomUUID(), playerId, region, rating);
    } catch (DuplicateKeyException e) {
      throw new ConflictException("Player " + playerId + " is already searching for a match");
    }
  }

  public Ticket ticket(UUID id) {
    return store
        .findTicket(id)
        .orElseThrow(() -> new NotFoundException("Ticket " + id + " not found"));
  }

  @Transactional
  public void cancel(UUID id) {
    Ticket t = ticket(id);
    if (!store.cancelTicket(id)) {
      throw new ConflictException("Ticket " + id + " is " + t.status() + " and can't be cancelled");
    }
  }

  /**
   * One matching pass for a region. Returns the number of matches formed, or -1 if another replica
   * holds the region right now.
   */
  @Transactional
  public int runMatching(String region) {
    if (!store.tryLockRegion(region)) {
      return -1;
    }
    List<Candidate> searching = store.lockSearching(region, batchLimit);
    List<FormedMatch> matches = former.form(searching);
    for (FormedMatch m : matches) {
      UUID matchId = UUID.randomUUID();
      store.insertMatch(matchId, region, m.spread());
      assign(matchId, m.team0(), 0);
      assign(matchId, m.team1(), 1);
      formed.increment();
      spreads.record(m.spread());
    }
    return matches.size();
  }

  private void assign(UUID matchId, List<Candidate> team, int teamIndex) {
    for (Candidate c : team) {
      double waited = store.assignTicket(c.ticketId(), matchId, teamIndex);
      waits.record(Duration.ofMillis(Math.round(waited * 1000)));
    }
  }
}
