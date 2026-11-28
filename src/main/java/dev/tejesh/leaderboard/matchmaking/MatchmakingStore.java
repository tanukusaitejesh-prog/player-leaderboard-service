package dev.tejesh.leaderboard.matchmaking;

import dev.tejesh.leaderboard.matchmaking.MatchFormer.Candidate;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for tickets, matches and ratings. Plain JDBC because the queue depends on row locks ({@code
 * FOR UPDATE SKIP LOCKED}) and advisory locks, which are clearer written out than hidden behind
 * JPA. All timestamps come from the database clock, so every replica agrees on them.
 */
@Repository
public class MatchmakingStore {

  public enum MatchStatus {
    ALLOCATING,
    ACTIVE,
    COMPLETED,
    INTERRUPTED,
    FAILED
  }

  public record Ticket(
      UUID id,
      UUID playerId,
      String region,
      String status,
      double rating,
      UUID matchId,
      Integer team,
      Instant createdAt,
      Instant matchedAt) {}

  public record Match(
      UUID id,
      String region,
      MatchStatus status,
      double ratingSpread,
      String serverName,
      String serverAddress,
      Integer serverPort,
      String serverBuild,
      int allocationAttempts,
      Integer winningTeam,
      Instant createdAt,
      Instant startedAt,
      Instant endedAt) {}

  public record MatchPlayer(UUID playerId, String username, int team, double rating) {}

  public record RatingEntry(UUID playerId, String username, double rating, int matchesPlayed) {}

  public record Stats(
      long matchesCreated,
      long matchesActive,
      long matchesAllocating,
      long matchesCompleted,
      long matchesInterrupted,
      long matchesFailed,
      long ticketsSearching,
      long ticketsMatched,
      double waitP50Seconds,
      double waitP95Seconds,
      double waitMaxSeconds,
      double spreadAverage,
      double spreadP95,
      long ratedPlayers,
      Double ratingSkillCorrelation) {}

  private static final String MATCH_COLUMNS =
      "id, region, status, rating_spread, server_name, server_address, server_port, server_build,"
          + " allocation_attempts, winning_team, created_at, started_at, ended_at";

  private final JdbcClient jdbc;

  public MatchmakingStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** Creates the rating row on first use and returns the current rating. */
  public double ensureRating(UUID playerId) {
    jdbc.sql("INSERT INTO player_ratings (player_id) VALUES (?) ON CONFLICT DO NOTHING")
        .param(playerId)
        .update();
    return jdbc.sql("SELECT rating FROM player_ratings WHERE player_id = ?")
        .param(playerId)
        .query(Double.class)
        .single();
  }

  /** Throws {@code DuplicateKeyException} if the player already has a searching ticket. */
  public Ticket insertTicket(UUID id, UUID playerId, String region, double rating) {
    jdbc.sql(
            "INSERT INTO match_tickets (id, player_id, region, status, rating)"
                + " VALUES (?, ?, ?, 'SEARCHING', ?)")
        .params(id, playerId, region, rating)
        .update();
    return findTicket(id).orElseThrow();
  }

  public Optional<Ticket> findTicket(UUID id) {
    return jdbc.sql(
            "SELECT id, player_id, region, status, rating, match_id, team, created_at, matched_at"
                + " FROM match_tickets WHERE id = ?")
        .param(id)
        .query(MatchmakingStore::ticket)
        .optional();
  }

  /** Returns true if the ticket was still searching and is now cancelled. */
  public boolean cancelTicket(UUID id) {
    return jdbc.sql(
                "UPDATE match_tickets SET status = 'CANCELLED' WHERE id = ? AND status = 'SEARCHING'")
            .param(id)
            .update()
        == 1;
  }

  /**
   * One matcher per region at a time, across all replicas. Transaction-scoped, so it is released on
   * commit or rollback, including when the replica dies.
   */
  public boolean tryLockRegion(String region) {
    return Boolean.TRUE.equals(
        jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtext(?))")
            .param("matchmaking:" + region)
            .query(Boolean.class)
            .single());
  }

  /** Locks searching tickets; a ticket being cancelled right now is skipped, not waited for. */
  public List<Candidate> lockSearching(String region, int limit) {
    return jdbc.sql(
            "SELECT id, player_id, rating, EXTRACT(EPOCH FROM (now() - created_at)) AS waited"
                + " FROM match_tickets WHERE region = ? AND status = 'SEARCHING'"
                + " ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED")
        .params(region, limit)
        .query(
            (rs, i) ->
                new Candidate(
                    rs.getObject("id", UUID.class),
                    rs.getObject("player_id", UUID.class),
                    rs.getDouble("rating"),
                    rs.getDouble("waited")))
        .list();
  }

  public void insertMatch(UUID id, String region, double spread) {
    jdbc.sql(
            "INSERT INTO matches (id, region, status, rating_spread) VALUES (?, ?, 'ALLOCATING', ?)")
        .params(id, region, spread)
        .update();
  }

  /** Returns the seconds the ticket waited. */
  public double assignTicket(UUID ticketId, UUID matchId, int team) {
    return jdbc.sql(
            "UPDATE match_tickets SET status = 'MATCHED', match_id = ?, team = ?, matched_at = now()"
                + " WHERE id = ? RETURNING EXTRACT(EPOCH FROM (matched_at - created_at))")
        .params(matchId, team, ticketId)
        .query(Double.class)
        .single();
  }

  /** Matches waiting for a server whose retry time has come, locked for this worker only. */
  public List<Match> lockAllocating(int limit) {
    return jdbc.sql(
            "SELECT "
                + MATCH_COLUMNS
                + " FROM matches WHERE status = 'ALLOCATING' AND next_attempt_at <= now()"
                + " ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED")
        .param(limit)
        .query(MatchmakingStore::match)
        .list();
  }

  public Optional<Match> findMatch(UUID id) {
    return jdbc.sql("SELECT " + MATCH_COLUMNS + " FROM matches WHERE id = ?")
        .param(id)
        .query(MatchmakingStore::match)
        .optional();
  }

  public Optional<Match> lockMatch(UUID id) {
    return jdbc.sql("SELECT " + MATCH_COLUMNS + " FROM matches WHERE id = ? FOR UPDATE")
        .param(id)
        .query(MatchmakingStore::match)
        .optional();
  }

  public List<MatchPlayer> matchPlayers(UUID matchId) {
    return jdbc.sql(
            "SELECT t.player_id, p.username, t.team, t.rating FROM match_tickets t"
                + " JOIN players p ON p.id = t.player_id WHERE t.match_id = ? ORDER BY t.team,"
                + " t.player_id")
        .param(matchId)
        .query(
            (rs, i) ->
                new MatchPlayer(
                    rs.getObject("player_id", UUID.class),
                    rs.getString("username"),
                    rs.getInt("team"),
                    rs.getDouble("rating")))
        .list();
  }

  public void recordServer(UUID matchId, String name, String address, int port, String build) {
    jdbc.sql(
            "UPDATE matches SET server_name = ?, server_address = ?, server_port = ?, server_build"
                + " = ? WHERE id = ?")
        .params(name, address, port, build, matchId)
        .update();
  }

  public void markActive(UUID matchId) {
    jdbc.sql("UPDATE matches SET status = 'ACTIVE', started_at = now() WHERE id = ?")
        .param(matchId)
        .update();
  }

  /** Schedules another allocation attempt. {@code clearServer} gives up on the current server. */
  public void retryLater(UUID matchId, int attempts, long delayMillis, boolean clearServer) {
    jdbc.sql(
            "UPDATE matches SET allocation_attempts = ?, next_attempt_at = now()"
                + " + CAST(? AS double precision) * interval '1 millisecond'"
                + (clearServer
                    ? ", server_name = NULL, server_address = NULL, server_port = NULL,"
                        + " server_build = NULL"
                    : "")
                + " WHERE id = ?")
        .params(attempts, delayMillis, matchId)
        .update();
  }

  public void markCompleted(UUID matchId, int winningTeam) {
    jdbc.sql(
            "UPDATE matches SET status = 'COMPLETED', winning_team = ?, ended_at = now() WHERE id"
                + " = ?")
        .params(winningTeam, matchId)
        .update();
  }

  /** For INTERRUPTED and FAILED, which have no winner. */
  public void markEnded(UUID matchId, MatchStatus status) {
    jdbc.sql("UPDATE matches SET status = ?, ended_at = now() WHERE id = ?")
        .params(status.name(), matchId)
        .update();
  }

  /**
   * Locks rating rows in player-id order, so two results touching the same players can't deadlock.
   */
  public Map<UUID, Double> lockRatings(Collection<UUID> playerIds) {
    Map<UUID, Double> ratings = new LinkedHashMap<>();
    jdbc.sql(
            "SELECT player_id, rating FROM player_ratings WHERE player_id IN (:ids)"
                + " ORDER BY player_id FOR UPDATE")
        .param("ids", new ArrayList<>(playerIds))
        .query(
            (ResultSet rs) -> {
              ratings.put(rs.getObject("player_id", UUID.class), rs.getDouble("rating"));
            });
    return ratings;
  }

  public void updateRating(UUID playerId, double rating) {
    jdbc.sql(
            "UPDATE player_ratings SET rating = ?, matches_played = matches_played + 1, updated_at"
                + " = now() WHERE player_id = ?")
        .params(rating, playerId)
        .update();
  }

  public List<RatingEntry> topRatings(int limit) {
    return jdbc.sql(
            "SELECT r.player_id, p.username, r.rating, r.matches_played FROM player_ratings r"
                + " JOIN players p ON p.id = r.player_id WHERE r.matches_played > 0"
                + " ORDER BY r.rating DESC LIMIT ?")
        .param(limit)
        .query(
            (rs, i) ->
                new RatingEntry(
                    rs.getObject("player_id", UUID.class),
                    rs.getString("username"),
                    rs.getDouble("rating"),
                    rs.getInt("matches_played")))
        .list();
  }

  /**
   * Counts for everything that happened since {@code since}, plus what is in flight now. The
   * correlation compares ratings with the hidden skill simulated bots carry in their usernames
   * ("..._s1730"); it is null when there are no such players.
   */
  public Stats stats(Instant since) {
    Timestamp from = Timestamp.from(since);
    return jdbc.sql(
            """
            SELECT
              (SELECT count(*) FROM matches WHERE created_at >= :since) AS created,
              (SELECT count(*) FROM matches WHERE status = 'ACTIVE') AS active,
              (SELECT count(*) FROM matches WHERE status = 'ALLOCATING') AS allocating,
              (SELECT count(*) FROM matches WHERE status = 'COMPLETED' AND ended_at >= :since) AS completed,
              (SELECT count(*) FROM matches WHERE status = 'INTERRUPTED' AND ended_at >= :since) AS interrupted,
              (SELECT count(*) FROM matches WHERE status = 'FAILED' AND ended_at >= :since) AS failed,
              (SELECT count(*) FROM match_tickets WHERE status = 'SEARCHING') AS searching,
              w.matched, w.p50, w.p95, w.max_wait,
              s.avg_spread, s.p95_spread,
              r.rated, r.corr
            FROM
              (SELECT count(*) AS matched,
                      percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (matched_at - created_at))) AS p50,
                      percentile_cont(0.95) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM (matched_at - created_at))) AS p95,
                      max(EXTRACT(EPOCH FROM (matched_at - created_at))) AS max_wait
                 FROM match_tickets WHERE matched_at >= :since) w,
              (SELECT avg(rating_spread) AS avg_spread,
                      percentile_cont(0.95) WITHIN GROUP (ORDER BY rating_spread) AS p95_spread
                 FROM matches WHERE created_at >= :since) s,
              (SELECT count(*) AS rated,
                      corr(r.rating, substring(p.username FROM '_s([0-9]+)$')::double precision) AS corr
                 FROM player_ratings r JOIN players p ON p.id = r.player_id
                WHERE r.matches_played >= 5) r
            """)
        .param("since", from)
        .query(
            (rs, i) ->
                new Stats(
                    rs.getLong("created"),
                    rs.getLong("active"),
                    rs.getLong("allocating"),
                    rs.getLong("completed"),
                    rs.getLong("interrupted"),
                    rs.getLong("failed"),
                    rs.getLong("searching"),
                    rs.getLong("matched"),
                    rs.getDouble("p50"),
                    rs.getDouble("p95"),
                    rs.getDouble("max_wait"),
                    rs.getDouble("avg_spread"),
                    rs.getDouble("p95_spread"),
                    rs.getLong("rated"),
                    (Double) rs.getObject("corr")))
        .single();
  }

  private static Ticket ticket(ResultSet rs, int row) throws SQLException {
    return new Ticket(
        rs.getObject("id", UUID.class),
        rs.getObject("player_id", UUID.class),
        rs.getString("region"),
        rs.getString("status"),
        rs.getDouble("rating"),
        rs.getObject("match_id", UUID.class),
        (Integer) rs.getObject("team", Integer.class),
        instant(rs.getTimestamp("created_at")),
        instant(rs.getTimestamp("matched_at")));
  }

  private static Match match(ResultSet rs, int row) throws SQLException {
    return new Match(
        rs.getObject("id", UUID.class),
        rs.getString("region"),
        MatchStatus.valueOf(rs.getString("status")),
        rs.getDouble("rating_spread"),
        rs.getString("server_name"),
        rs.getString("server_address"),
        rs.getObject("server_port", Integer.class),
        rs.getString("server_build"),
        rs.getInt("allocation_attempts"),
        rs.getObject("winning_team", Integer.class),
        instant(rs.getTimestamp("created_at")),
        instant(rs.getTimestamp("started_at")),
        instant(rs.getTimestamp("ended_at")));
  }

  private static Instant instant(Timestamp ts) {
    return ts == null ? null : ts.toInstant();
  }
}
