package dev.tejesh.leaderboard.matchmaking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class EloTest {

  @Test
  void evenTeamsMoveByHalfK() {
    assertThat(Elo.expected(1500, 1500)).isEqualTo(0.5);
    assertThat(Elo.team0Delta(1500, 1500, 0)).isEqualTo(16.0);
    assertThat(Elo.team0Delta(1500, 1500, 1)).isEqualTo(-16.0);
  }

  @Test
  void upsetsMoveRatingsMoreThanExpectedWins() {
    // A 400-point favourite is expected to win 10/11 of the time.
    assertThat(Elo.expected(1900, 1500)).isCloseTo(10.0 / 11, within(1e-9));
    assertThat(Elo.team0Delta(1900, 1500, 0)).isCloseTo(32.0 / 11, within(1e-9));
    assertThat(Elo.team0Delta(1900, 1500, 1)).isCloseTo(-320.0 / 11, within(1e-9));
  }

  @Test
  void rejectsUnknownTeams() {
    assertThatThrownBy(() -> Elo.team0Delta(1500, 1500, 2))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
