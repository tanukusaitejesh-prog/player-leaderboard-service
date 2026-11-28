package dev.tejesh.leaderboard.matchmaking;

import dev.tejesh.leaderboard.matchmaking.FleetClient.PlayerSlot;
import dev.tejesh.leaderboard.matchmaking.FleetClient.Server;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Match;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.MatchStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Gets a game server for every formed match and starts the match on it.
 *
 * <p>Same shape as the outbox publisher: rows are claimed with {@code FOR UPDATE SKIP LOCKED}, so
 * every replica can run this and no match is handled twice. If the fleet has no Ready server (a
 * spike outran the buffer, or a rollout is in progress), the match waits with exponential backoff
 * instead of failing; it fails only after {@code max-attempts}.
 */
@Component
public class MatchAllocationWorker {

  private static final Logger log = LoggerFactory.getLogger(MatchAllocationWorker.class);
  private static final long MAX_BACKOFF_MS = 2000;

  private final MatchmakingStore store;
  private final FleetClient fleet;
  private final TransactionOperations transactions;
  private final int batchSize;
  private final int maxAttempts;
  private final Counter started;
  private final Counter noServer;
  private final Counter failed;

  public MatchAllocationWorker(
      MatchmakingStore store,
      FleetClient fleet,
      TransactionOperations transactions,
      MeterRegistry registry,
      @Value("${matchmaking.allocation.batch-size:10}") int batchSize,
      @Value("${matchmaking.allocation.max-attempts:150}") int maxAttempts) {
    this.store = store;
    this.fleet = fleet;
    this.transactions = transactions;
    this.batchSize = batchSize;
    this.maxAttempts = maxAttempts;
    this.started = registry.counter("matchmaking.matches.started");
    this.noServer = registry.counter("matchmaking.allocation.no_server");
    this.failed = registry.counter("matchmaking.matches.failed");
  }

  @Scheduled(fixedDelayString = "${matchmaking.allocation.poll-delay-ms:200}")
  public void poll() {
    if (fleet.configured()) {
      allocateBatch();
    }
  }

  /** Returns the number of matches started. */
  public int allocateBatch() {
    Integer count =
        transactions.execute(
            status -> {
              int n = 0;
              for (Match m : store.lockAllocating(batchSize)) {
                if (process(m)) {
                  n++;
                }
              }
              return n;
            });
    return count == null ? 0 : count;
  }

  private boolean process(Match m) {
    int attempt = m.allocationAttempts() + 1;
    Server server = null;
    try {
      if (m.serverAddress() != null) {
        // A previous attempt got a server but couldn't start the match; retry the same one.
        server = new Server(m.serverName(), m.serverAddress(), m.serverPort(), m.serverBuild());
      } else {
        Optional<Server> allocated = fleet.allocate(m.id());
        if (allocated.isEmpty()) {
          noServer.increment();
          retry(m, attempt, false);
          return false;
        }
        server = allocated.get();
        store.recordServer(m.id(), server.name(), server.address(), server.port(), server.build());
      }
      List<PlayerSlot> roster =
          store.matchPlayers(m.id()).stream()
              .map(p -> new PlayerSlot(p.playerId(), p.username(), p.team(), p.rating()))
              .toList();
      fleet.startMatch(server, m.id(), roster);
      store.markActive(m.id());
      started.increment();
      return true;
    } catch (RuntimeException e) {
      log.warn("match {} attempt {} failed: {}", m.id(), attempt, e.getMessage());
      // After a few failed starts on the same server, assume it is gone and allocate another.
      // The server's allocation lease makes it exit on its own if it is still alive.
      retry(m, attempt, server != null && attempt % 3 == 0);
      return false;
    }
  }

  private void retry(Match m, int attempt, boolean clearServer) {
    if (attempt >= maxAttempts) {
      store.markEnded(m.id(), MatchStatus.FAILED);
      failed.increment();
      return;
    }
    store.retryLater(m.id(), attempt, backoffMillis(attempt), clearServer);
  }

  static long backoffMillis(int attempt) {
    long delay = 100L << Math.min(attempt, 10);
    return Math.min(delay, MAX_BACKOFF_MS);
  }
}
