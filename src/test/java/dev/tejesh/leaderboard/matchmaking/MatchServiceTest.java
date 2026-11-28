package dev.tejesh.leaderboard.matchmaking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Match;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.MatchPlayer;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.MatchStatus;
import dev.tejesh.leaderboard.web.ConflictException;
import dev.tejesh.leaderboard.web.NotFoundException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MatchServiceTest {

  private final MatchmakingStore store = mock(MatchmakingStore.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final MatchService service = new MatchService(store, registry);
  private final UUID id = UUID.randomUUID();

  private Match match(MatchStatus status) {
    return new Match(
        id, "eu", status, 50, "gs-1", "10.0.0.1", 7654, "abc", 1, null, Instant.EPOCH, null, null);
  }

  @Test
  void completeMovesEveryPlayerByTheTeamDelta() {
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    UUID c = UUID.randomUUID();
    UUID d = UUID.randomUUID();
    when(store.lockMatch(id)).thenReturn(Optional.of(match(MatchStatus.ACTIVE)));
    when(store.matchPlayers(id))
        .thenReturn(
            List.of(
                new MatchPlayer(a, "a", 0, 1500),
                new MatchPlayer(b, "b", 0, 1500),
                new MatchPlayer(c, "c", 1, 1500),
                new MatchPlayer(d, "d", 1, 1500)));
    when(store.lockRatings(anyCollection()))
        .thenReturn(Map.of(a, 1500.0, b, 1500.0, c, 1500.0, d, 1500.0));
    when(store.findMatch(id)).thenReturn(Optional.of(match(MatchStatus.COMPLETED)));

    service.complete(id, 1);

    verify(store).updateRating(a, 1484.0);
    verify(store).updateRating(b, 1484.0);
    verify(store).updateRating(c, 1516.0);
    verify(store).updateRating(d, 1516.0);
    verify(store).markCompleted(id, 1);
    assertThat(registry.counter("matchmaking.matches.completed").count()).isEqualTo(1);
  }

  @Test
  void completeIsIdempotent() {
    when(store.lockMatch(id)).thenReturn(Optional.of(match(MatchStatus.COMPLETED)));

    assertThat(service.complete(id, 0).status()).isEqualTo(MatchStatus.COMPLETED);
    verify(store, never()).updateRating(any(), anyDouble());
    verify(store, never()).markCompleted(any(), anyInt());
  }

  @Test
  void completeRejectsAnInterruptedMatch() {
    when(store.lockMatch(id)).thenReturn(Optional.of(match(MatchStatus.INTERRUPTED)));
    assertThatThrownBy(() -> service.complete(id, 0)).isInstanceOf(ConflictException.class);
  }

  @Test
  void completeUnknownMatchIsNotFound() {
    when(store.lockMatch(id)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.complete(id, 0)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void interruptEndsActiveMatchesOnceAndRejectsFinishedOnes() {
    when(store.lockMatch(id)).thenReturn(Optional.of(match(MatchStatus.ACTIVE)));
    when(store.findMatch(id)).thenReturn(Optional.of(match(MatchStatus.INTERRUPTED)));
    service.interrupt(id);
    verify(store).markEnded(id, MatchStatus.INTERRUPTED);
    assertThat(registry.counter("matchmaking.matches.interrupted").count()).isEqualTo(1);

    when(store.lockMatch(id)).thenReturn(Optional.of(match(MatchStatus.INTERRUPTED)));
    assertThat(service.interrupt(id).status()).isEqualTo(MatchStatus.INTERRUPTED);

    when(store.lockMatch(id)).thenReturn(Optional.of(match(MatchStatus.COMPLETED)));
    assertThatThrownBy(() -> service.interrupt(id)).isInstanceOf(ConflictException.class);
  }

  @Test
  void getUnknownMatchIsNotFound() {
    when(store.findMatch(id)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.get(id)).isInstanceOf(NotFoundException.class);
  }
}
