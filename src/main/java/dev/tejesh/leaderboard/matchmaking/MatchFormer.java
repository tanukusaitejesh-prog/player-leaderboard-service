package dev.tejesh.leaderboard.matchmaking;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Groups searching players into balanced matches. Pure: no I/O, no clock.
 *
 * <p>The trade-off every matchmaker makes is fairness against waiting. Each ticket accepts
 * opponents within a rating window that starts narrow and widens the longer it waits, up to a cap.
 * Two players can meet only if each is inside the other's window, so a new player with a narrow
 * window is not dragged into a lopsided game by a veteran who has waited long. The oldest ticket
 * anchors each match, which bounds how long anyone waits once a compatible group exists.
 */
public final class MatchFormer {

  /** A searching ticket as the matcher sees it. */
  public record Candidate(UUID ticketId, UUID playerId, double rating, double waitSeconds) {}

  /** A match of two teams. {@code spread} is the gap between the best and worst rating. */
  public record FormedMatch(List<Candidate> team0, List<Candidate> team1, double spread) {}

  private final int teamSize;
  private final double baseWindow;
  private final double widenPerSecond;
  private final double maxWindow;

  public MatchFormer(int teamSize, double baseWindow, double widenPerSecond, double maxWindow) {
    if (teamSize < 1) {
      throw new IllegalArgumentException("teamSize must be at least 1");
    }
    this.teamSize = teamSize;
    this.baseWindow = baseWindow;
    this.widenPerSecond = widenPerSecond;
    this.maxWindow = maxWindow;
  }

  /** How far from its own rating a ticket accepts opponents after waiting this long. */
  public double window(double waitSeconds) {
    return Math.min(maxWindow, baseWindow + widenPerSecond * Math.max(0, waitSeconds));
  }

  /**
   * Forms as many matches as the pool allows. Runs in O(n² log n) for n searching tickets, which is
   * fine for the few hundred a region holds at once; a larger queue would bucket by rating.
   */
  public List<FormedMatch> form(List<Candidate> searching) {
    int size = teamSize * 2;
    List<Candidate> pool = new ArrayList<>(searching);
    pool.sort(Comparator.comparingDouble(Candidate::waitSeconds).reversed());
    Set<UUID> used = new HashSet<>();
    List<FormedMatch> matches = new ArrayList<>();

    for (Candidate anchor : pool) {
      if (used.contains(anchor.ticketId())) {
        continue;
      }
      double anchorWindow = window(anchor.waitSeconds());
      List<Candidate> group =
          pool.stream()
              .filter(c -> !c.ticketId().equals(anchor.ticketId()))
              .filter(c -> !used.contains(c.ticketId()))
              .filter(
                  c ->
                      Math.abs(c.rating() - anchor.rating())
                          <= Math.min(anchorWindow, window(c.waitSeconds())))
              .sorted(Comparator.comparingDouble(c -> Math.abs(c.rating() - anchor.rating())))
              .limit(size - 1L)
              .collect(ArrayList::new, ArrayList::add, ArrayList::addAll);
      if (group.size() < size - 1) {
        continue;
      }
      group.add(anchor);
      group.forEach(c -> used.add(c.ticketId()));
      matches.add(balance(group));
    }
    return matches;
  }

  /**
   * Splits a group into two teams with close average ratings: strongest first, each player to the
   * team with the lower total that still has room. For 2v2 that pairs best with worst.
   */
  FormedMatch balance(List<Candidate> group) {
    List<Candidate> sorted = new ArrayList<>(group);
    sorted.sort(Comparator.comparingDouble(Candidate::rating).reversed());
    List<Candidate> team0 = new ArrayList<>();
    List<Candidate> team1 = new ArrayList<>();
    double sum0 = 0;
    double sum1 = 0;
    for (Candidate c : sorted) {
      boolean toTeam0 = team1.size() == teamSize || (team0.size() < teamSize && sum0 <= sum1);
      if (toTeam0) {
        team0.add(c);
        sum0 += c.rating();
      } else {
        team1.add(c);
        sum1 += c.rating();
      }
    }
    double spread = sorted.get(0).rating() - sorted.get(sorted.size() - 1).rating();
    return new FormedMatch(List.copyOf(team0), List.copyOf(team1), spread);
  }
}
