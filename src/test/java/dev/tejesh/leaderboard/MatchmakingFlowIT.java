package dev.tejesh.leaderboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Queue -> match -> allocate -> start -> result -> ratings, against real PostgreSQL. A small HTTP
 * server plays both the fleet allocator and the game server.
 */
class MatchmakingFlowIT extends AbstractIntegrationIT {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<JsonNode> STARTED = new CopyOnWriteArrayList<>();
  private static final AtomicInteger ALLOCATIONS = new AtomicInteger();
  private static final HttpServer FAKE_FLEET = startFakeFleet();

  @Autowired private TestRestTemplate http;

  @DynamicPropertySource
  static void fleet(DynamicPropertyRegistry registry) {
    registry.add(
        "matchmaking.allocator-url", () -> "http://127.0.0.1:" + FAKE_FLEET.getAddress().getPort());
    registry.add("matchmaking.tick-ms", () -> "100");
    registry.add("matchmaking.allocation.poll-delay-ms", () -> "100");
  }

  @AfterAll
  static void stopFleet() {
    FAKE_FLEET.stop(0);
  }

  private static HttpServer startFakeFleet() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      int port = server.getAddress().getPort();
      server.createContext(
          "/v1/allocate",
          exchange -> {
            int n = ALLOCATIONS.incrementAndGet();
            byte[] body =
                JSON.writeValueAsBytes(
                    Map.of(
                        "name", "arena-" + n, "address", "127.0.0.1", "port", port, "build", "v1"));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
          });
      server.createContext(
          "/match",
          exchange -> {
            STARTED.add(JSON.readTree(exchange.getRequestBody()));
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
          });
      server.start();
      return server;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private UUID player(String name) {
    ResponseEntity<JsonNode> r =
        http.postForEntity("/api/v1/players", Map.of("username", name), JsonNode.class);
    assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    return UUID.fromString(r.getBody().get("id").asText());
  }

  private UUID enqueue(UUID playerId) {
    ResponseEntity<JsonNode> r =
        http.postForEntity(
            "/api/v1/matchmaking/tickets",
            Map.of("playerId", playerId, "region", "eu"),
            JsonNode.class);
    assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    return UUID.fromString(r.getBody().get("id").asText());
  }

  private JsonNode get(String path) {
    return http.getForObject(path, JsonNode.class);
  }

  /** Queues four new players and waits until their match is ACTIVE on a game server. */
  private UUID playMatch(String prefix) {
    String suffix = Long.toString(System.nanoTime() % 1_000_000);
    List<UUID> tickets = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      tickets.add(enqueue(player(prefix + suffix + "_" + i)));
    }
    await()
        .atMost(Duration.ofSeconds(20))
        .until(
            () ->
                tickets.stream()
                    .allMatch(
                        t ->
                            "MATCHED"
                                .equals(
                                    get("/api/v1/matchmaking/tickets/" + t)
                                        .get("status")
                                        .asText())));
    Set<String> matchIds =
        tickets.stream()
            .map(t -> get("/api/v1/matchmaking/tickets/" + t).get("matchId").asText())
            .collect(Collectors.toSet());
    assertThat(matchIds).hasSize(1);
    UUID matchId = UUID.fromString(matchIds.iterator().next());
    await()
        .atMost(Duration.ofSeconds(20))
        .until(() -> "ACTIVE".equals(get("/api/v1/matches/" + matchId).get("status").asText()));
    return matchId;
  }

  @Test
  void matchesAllocatesAndRatesPlayers() {
    Instant since = Instant.now().minusSeconds(1);

    UUID first = playMatch("mmA");
    JsonNode started =
        STARTED.stream()
            .filter(n -> n.get("matchId").asText().equals(first.toString()))
            .findFirst()
            .orElseThrow();
    assertThat(started.get("players")).hasSize(4);
    JsonNode match = get("/api/v1/matches/" + first);
    assertThat(match.get("server").get("build").asText()).isEqualTo("v1");

    // Team 0 wins an even match: +16 for each winner, -16 for each loser.
    ResponseEntity<JsonNode> result =
        http.postForEntity(
            "/api/v1/matches/" + first + "/result", Map.of("winningTeam", 0), JsonNode.class);
    assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(result.getBody().get("status").asText()).isEqualTo("COMPLETED");
    // A retried report is harmless; an interruption after completion is refused.
    assertThat(
            http.postForEntity(
                    "/api/v1/matches/" + first + "/result",
                    Map.of("winningTeam", 1),
                    JsonNode.class)
                .getBody()
                .get("winningTeam")
                .asInt())
        .isZero();
    assertThat(
            http.postForEntity("/api/v1/matches/" + first + "/interrupted", null, JsonNode.class)
                .getStatusCode())
        .isEqualTo(HttpStatus.CONFLICT);

    JsonNode top = get("/api/v1/ratings/top?limit=100");
    List<Double> mine = new ArrayList<>();
    for (JsonNode p : match.get("players")) {
      for (JsonNode row : top) {
        if (row.get("playerId").asText().equals(p.get("playerId").asText())) {
          mine.add(row.get("rating").asDouble());
          assertThat(row.get("rating").asDouble())
              .isEqualTo(p.get("team").asInt() == 0 ? 1516.0 : 1484.0);
        }
      }
    }
    assertThat(mine).hasSize(4);

    // A server killed mid-match reports the interruption; no rating changes.
    UUID second = playMatch("mmB");
    assertThat(
            http.postForEntity("/api/v1/matches/" + second + "/interrupted", null, JsonNode.class)
                .getBody()
                .get("status")
                .asText())
        .isEqualTo("INTERRUPTED");

    JsonNode stats = get("/api/v1/matchmaking/stats?since=" + since);
    assertThat(stats.get("matchesCompleted").asLong()).isGreaterThanOrEqualTo(1);
    assertThat(stats.get("matchesInterrupted").asLong()).isGreaterThanOrEqualTo(1);
    assertThat(stats.get("ticketsMatched").asLong()).isGreaterThanOrEqualTo(8);
  }

  @Test
  void aPlayerCanHoldOnlyOneSearchingTicketAndCanCancelIt() {
    UUID p = player("solo" + System.nanoTime() % 1_000_000);
    UUID ticket = enqueue(p);
    ResponseEntity<String> again =
        http.postForEntity(
            "/api/v1/matchmaking/tickets", Map.of("playerId", p, "region", "eu"), String.class);
    assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

    http.delete("/api/v1/matchmaking/tickets/" + ticket);
    assertThat(get("/api/v1/matchmaking/tickets/" + ticket).get("status").asText())
        .isEqualTo("CANCELLED");
  }
}
