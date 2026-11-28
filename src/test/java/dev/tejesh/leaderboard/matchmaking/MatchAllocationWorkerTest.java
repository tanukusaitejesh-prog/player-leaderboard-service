package dev.tejesh.leaderboard.matchmaking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.tejesh.leaderboard.matchmaking.FleetClient.Server;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Match;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.MatchPlayer;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.MatchStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

class MatchAllocationWorkerTest {

  private final MatchmakingStore store = mock(MatchmakingStore.class);
  private final FleetClient fleet = mock(FleetClient.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final MatchAllocationWorker worker =
      new MatchAllocationWorker(
          store, fleet, TransactionOperations.withoutTransaction(), registry, 10, 5);
  private final UUID id = UUID.randomUUID();
  private final Server server = new Server("arena-x", "10.0.0.9", 7654, "abc");

  private Match allocating(int attempts, boolean withServer) {
    return new Match(
        id,
        "eu",
        MatchStatus.ALLOCATING,
        10,
        withServer ? "arena-x" : null,
        withServer ? "10.0.0.9" : null,
        withServer ? 7654 : null,
        withServer ? "abc" : null,
        attempts,
        null,
        Instant.EPOCH,
        null,
        null);
  }

  @Test
  void allocatesStartsAndActivatesTheMatch() {
    when(store.lockAllocating(10)).thenReturn(List.of(allocating(0, false)));
    when(fleet.allocate(id)).thenReturn(Optional.of(server));
    when(store.matchPlayers(id))
        .thenReturn(List.of(new MatchPlayer(UUID.randomUUID(), "p", 0, 1500)));

    assertThat(worker.allocateBatch()).isEqualTo(1);
    verify(store).recordServer(id, "arena-x", "10.0.0.9", 7654, "abc");
    verify(fleet).startMatch(eq(server), eq(id), any());
    verify(store).markActive(id);
  }

  @Test
  void waitsWithBackoffWhenTheFleetIsEmpty() {
    when(store.lockAllocating(10)).thenReturn(List.of(allocating(2, false)));
    when(fleet.allocate(id)).thenReturn(Optional.empty());

    assertThat(worker.allocateBatch()).isZero();
    verify(store).retryLater(id, 3, 800, false);
    assertThat(registry.counter("matchmaking.allocation.no_server").count()).isEqualTo(1);
  }

  @Test
  void retriesTheSameServerAndGivesItUpAfterThreeFailedStarts() {
    when(store.lockAllocating(10)).thenReturn(List.of(allocating(1, true)));
    doThrow(new IllegalStateException("connection refused"))
        .when(fleet)
        .startMatch(any(), any(), any());

    worker.allocateBatch();
    verify(fleet, never()).allocate(any());
    verify(store).retryLater(id, 2, 400, false);

    when(store.lockAllocating(10)).thenReturn(List.of(allocating(2, true)));
    worker.allocateBatch();
    verify(store).retryLater(id, 3, 800, true);
  }

  @Test
  void failsTheMatchAfterMaxAttempts() {
    when(store.lockAllocating(10)).thenReturn(List.of(allocating(4, false)));
    when(fleet.allocate(id)).thenReturn(Optional.empty());

    worker.allocateBatch();
    verify(store).markEnded(id, MatchStatus.FAILED);
    verify(store, never()).retryLater(any(), anyInt(), anyLong(), anyBoolean());
  }

  @Test
  void pollDoesNothingWithoutAnAllocator() {
    when(fleet.configured()).thenReturn(false);
    worker.poll();
    verify(store, never()).lockAllocating(anyInt());
  }

  @Test
  void backoffDoublesAndCaps() {
    assertThat(MatchAllocationWorker.backoffMillis(1)).isEqualTo(200);
    assertThat(MatchAllocationWorker.backoffMillis(3)).isEqualTo(800);
    assertThat(MatchAllocationWorker.backoffMillis(30)).isEqualTo(2000);
  }
}
