package dev.tejesh.leaderboard.matchmaking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tejesh.leaderboard.matchmaking.MatchFormer.Candidate;
import dev.tejesh.leaderboard.matchmaking.MatchFormer.FormedMatch;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MatchFormerTest {

  private final MatchFormer former = new MatchFormer(2, 100, 25, 600);

  private static Candidate c(double rating, double waited) {
    return new Candidate(UUID.randomUUID(), UUID.randomUUID(), rating, waited);
  }

  @Test
  void windowWidensWithWaitAndIsCapped() {
    assertThat(former.window(0)).isEqualTo(100);
    assertThat(former.window(4)).isEqualTo(200);
    assertThat(former.window(1000)).isEqualTo(600);
    assertThat(former.window(-5)).isEqualTo(100);
  }

  @Test
  void formsOneBalancedMatchFromCloseRatings() {
    List<FormedMatch> matches =
        former.form(List.of(c(1500, 3), c(1540, 2), c(1460, 1), c(1520, 0)));

    assertThat(matches).hasSize(1);
    FormedMatch m = matches.get(0);
    assertThat(m.team0()).hasSize(2);
    assertThat(m.team1()).hasSize(2);
    assertThat(m.spread()).isEqualTo(80);
    // Strongest and weakest together: 1540+1460 vs 1520+1500.
    assertThat(sum(m.team0()) - sum(m.team1())).isBetween(-40.0, 40.0);
  }

  @Test
  void newPlayersFarApartAreNotMatched() {
    assertThat(former.form(List.of(c(1000, 0), c(1500, 0), c(2000, 0), c(2500, 0)))).isEmpty();
  }

  @Test
  void waitingWidensTheWindowUntilAMatchForms() {
    List<Candidate> pool = List.of(c(1300, 0), c(1500, 0), c(1700, 0), c(1900, 0));
    assertThat(former.form(pool)).isEmpty();

    List<Candidate> later =
        pool.stream().map(x -> new Candidate(x.ticketId(), x.playerId(), x.rating(), 30)).toList();
    assertThat(former.form(later)).hasSize(1);
  }

  @Test
  void aLongWaitingVeteranCantPullInAFreshPlayerFarAway() {
    // The veteran's window is wide, but the fresh players' windows are not: both must agree.
    List<Candidate> pool = List.of(c(2000, 60), c(1500, 0), c(1520, 0), c(1480, 0));
    assertThat(former.form(pool)).isEmpty();
  }

  @Test
  void neverPutsATicketInTwoMatchesAndRespectsMutualWindows() {
    Random rng = new Random(7);
    List<Candidate> pool = new ArrayList<>();
    for (int i = 0; i < 400; i++) {
      pool.add(c(1500 + rng.nextGaussian() * 300, rng.nextDouble() * 40));
    }
    List<FormedMatch> matches = former.form(pool);

    Set<UUID> seen = new HashSet<>();
    for (FormedMatch m : matches) {
      List<Candidate> all = new ArrayList<>(m.team0());
      all.addAll(m.team1());
      assertThat(all).hasSize(4);
      all.forEach(x -> assertThat(seen.add(x.ticketId())).isTrue());
      assertThat(m.spread()).isLessThanOrEqualTo(2 * 600);
    }
    assertThat(matches.size()).isGreaterThan(50);
  }

  @Test
  void rejectsEmptyTeams() {
    assertThatThrownBy(() -> new MatchFormer(0, 1, 1, 1))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static double sum(List<Candidate> team) {
    return team.stream().mapToDouble(Candidate::rating).sum();
  }
}
