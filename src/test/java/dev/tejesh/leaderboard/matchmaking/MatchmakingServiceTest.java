package dev.tejesh.leaderboard.matchmaking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.tejesh.leaderboard.matchmaking.MatchFormer.Candidate;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Ticket;
import dev.tejesh.leaderboard.player.PlayerService;
import dev.tejesh.leaderboard.web.ConflictException;
import dev.tejesh.leaderboard.web.NotFoundException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

class MatchmakingServiceTest {

  private final MatchmakingStore store = mock(MatchmakingStore.class);
  private final PlayerService players = mock(PlayerService.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final MatchmakingService service =
      new MatchmakingService(store, players, registry, 2, 100, 25, 600, 2000);

  @Test
  void enqueueSnapshotsTheCurrentRating() {
    UUID player = UUID.randomUUID();
    when(store.ensureRating(player)).thenReturn(1612.0);
    Ticket ticket =
        new Ticket(UUID.randomUUID(), player, "eu", "SEARCHING", 1612, null, null, null, null);
    when(store.insertTicket(any(), eq(player), eq("eu"), eq(1612.0))).thenReturn(ticket);

    assertThat(service.enqueue(player, "eu")).isEqualTo(ticket);
    verify(players).get(player);
  }

  @Test
  void enqueueTwiceIsAConflict() {
    UUID player = UUID.randomUUID();
    when(store.insertTicket(any(), eq(player), eq("eu"), anyDouble()))
        .thenThrow(new DuplicateKeyException("uq_tickets_one_searching"));
    assertThatThrownBy(() -> service.enqueue(player, "eu")).isInstanceOf(ConflictException.class);
  }

  @Test
  void cancelOnlyWorksWhileSearching() {
    UUID id = UUID.randomUUID();
    Ticket matched = new Ticket(id, UUID.randomUUID(), "eu", "MATCHED", 1500, null, 0, null, null);
    when(store.findTicket(id)).thenReturn(Optional.of(matched));
    when(store.cancelTicket(id)).thenReturn(false);
    assertThatThrownBy(() -> service.cancel(id)).isInstanceOf(ConflictException.class);

    when(store.cancelTicket(id)).thenReturn(true);
    service.cancel(id);
    verify(store, times(2)).cancelTicket(id);
  }

  @Test
  void unknownTicketIsNotFound() {
    when(store.findTicket(any())).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.ticket(UUID.randomUUID()))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void skipsTheRegionWhenAnotherReplicaHoldsIt() {
    when(store.tryLockRegion("eu")).thenReturn(false);
    assertThat(service.runMatching("eu")).isEqualTo(-1);
    verify(store, never()).lockSearching(any(), anyInt());
  }

  @Test
  void storesFormedMatchesAndAssignsBothTeams() {
    when(store.tryLockRegion("eu")).thenReturn(true);
    List<Candidate> pool = List.of(cand(1500), cand(1510), cand(1490), cand(1505), cand(3000));
    when(store.lockSearching("eu", 2000)).thenReturn(pool);
    when(store.assignTicket(any(), any(), anyInt())).thenReturn(1.5);

    assertThat(service.runMatching("eu")).isEqualTo(1);
    verify(store).insertMatch(any(), eq("eu"), eq(20.0));
    verify(store, times(2)).assignTicket(any(), any(), eq(0));
    verify(store, times(2)).assignTicket(any(), any(), eq(1));
    assertThat(registry.counter("matchmaking.matches.formed").count()).isEqualTo(1);
  }

  private static Candidate cand(double rating) {
    return new Candidate(UUID.randomUUID(), UUID.randomUUID(), rating, 1);
  }
}
