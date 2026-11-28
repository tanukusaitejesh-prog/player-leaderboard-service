package dev.tejesh.leaderboard.matchmaking;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

/** Talks to the fleet operator's allocation API and to game servers. */
@Component
public class FleetClient {

  /** A server the allocator handed out. */
  public record Server(String name, String address, int port, String build) {}

  /** What a game server needs to start a match. */
  public record PlayerSlot(UUID playerId, String username, int team, double rating) {}

  private final RestClient http;
  private final String allocatorUrl;
  private final String fleet;

  public FleetClient(
      RestClient.Builder builder,
      @Value("${matchmaking.allocator-url:}") String allocatorUrl,
      @Value("${matchmaking.fleet:arena}") String fleet) {
    JdkClientHttpRequestFactory factory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
    factory.setReadTimeout(Duration.ofSeconds(3));
    this.http = builder.requestFactory(factory).build();
    this.allocatorUrl = allocatorUrl;
    this.fleet = fleet;
  }

  public boolean configured() {
    return !allocatorUrl.isBlank();
  }

  /** Empty when the fleet has no Ready server right now (HTTP 503), which is worth retrying. */
  public Optional<Server> allocate(UUID matchId) {
    try {
      return Optional.ofNullable(
          http.post()
              .uri(allocatorUrl + "/v1/allocate")
              .contentType(MediaType.APPLICATION_JSON)
              .body(Map.of("fleet", fleet, "matchId", matchId.toString()))
              .retrieve()
              .body(Server.class));
    } catch (HttpStatusCodeException e) {
      if (e.getStatusCode().isSameCodeAs(HttpStatus.SERVICE_UNAVAILABLE)) {
        return Optional.empty();
      }
      throw e;
    }
  }

  public void startMatch(Server server, UUID matchId, List<PlayerSlot> players) {
    http.post()
        .uri("http://" + server.address() + ":" + server.port() + "/match")
        .contentType(MediaType.APPLICATION_JSON)
        .body(Map.of("matchId", matchId.toString(), "players", players))
        .retrieve()
        .toBodilessEntity();
  }
}
