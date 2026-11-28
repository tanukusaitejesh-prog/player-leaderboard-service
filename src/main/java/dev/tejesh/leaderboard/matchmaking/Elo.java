package dev.tejesh.leaderboard.matchmaking;

/**
 * Team Elo: each team plays as its average rating, and every player on a team moves by the same
 * amount. Production games use richer models (TrueSkill, Glicko-2) that track uncertainty too; Elo
 * keeps the update easy to check, and CI measures how well it recovers the bots' hidden skill.
 */
public final class Elo {

  public static final double K = 32;

  private Elo() {}

  /** Probability that a side rated {@code a} beats a side rated {@code b}. */
  public static double expected(double a, double b) {
    return 1.0 / (1.0 + Math.pow(10, (b - a) / 400.0));
  }

  /** Rating change for every player on team 0. Team 1 players change by the negative. */
  public static double team0Delta(double team0Average, double team1Average, int winningTeam) {
    if (winningTeam != 0 && winningTeam != 1) {
      throw new IllegalArgumentException("winningTeam must be 0 or 1");
    }
    double score = winningTeam == 0 ? 1.0 : 0.0;
    return K * (score - expected(team0Average, team1Average));
  }
}
