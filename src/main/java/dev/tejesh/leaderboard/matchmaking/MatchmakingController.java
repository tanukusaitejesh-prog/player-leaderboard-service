package dev.tejesh.leaderboard.matchmaking;

import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.RatingEntry;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Stats;
import dev.tejesh.leaderboard.matchmaking.dto.EnqueueRequest;
import dev.tejesh.leaderboard.matchmaking.dto.MatchResponse;
import dev.tejesh.leaderboard.matchmaking.dto.MatchResultRequest;
import dev.tejesh.leaderboard.matchmaking.dto.TicketResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
public class MatchmakingController {

  private final MatchmakingService matchmaking;
  private final MatchService matches;
  private final List<String> regions;

  public MatchmakingController(
      MatchmakingService matchmaking,
      MatchService matches,
      @Value("${matchmaking.regions:eu,na}") List<String> regions) {
    this.matchmaking = matchmaking;
    this.matches = matches;
    this.regions = regions;
  }

  @PostMapping("/matchmaking/tickets")
  @ResponseStatus(HttpStatus.CREATED)
  public TicketResponse enqueue(@Valid @RequestBody EnqueueRequest request) {
    if (!regions.contains(request.region())) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "Unknown region '" + request.region() + "'; use one of " + regions);
    }
    return TicketResponse.from(matchmaking.enqueue(request.playerId(), request.region()));
  }

  @GetMapping("/matchmaking/tickets/{id}")
  public TicketResponse ticket(@PathVariable UUID id) {
    return TicketResponse.from(matchmaking.ticket(id));
  }

  @DeleteMapping("/matchmaking/tickets/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void cancel(@PathVariable UUID id) {
    matchmaking.cancel(id);
  }

  /** Counts since {@code since} (default: the last hour), plus what is in flight now. */
  @GetMapping("/matchmaking/stats")
  public Stats stats(@RequestParam(required = false) Instant since) {
    return matches.stats(since != null ? since : Instant.now().minusSeconds(3600));
  }

  @GetMapping("/matches/{id}")
  public MatchResponse match(@PathVariable UUID id) {
    return MatchResponse.from(matches.get(id), matches.players(id));
  }

  /** Called by the game server when the match ends. Safe to retry. */
  @PostMapping("/matches/{id}/result")
  public MatchResponse result(
      @PathVariable UUID id, @Valid @RequestBody MatchResultRequest request) {
    return MatchResponse.from(matches.complete(id, request.winningTeam()), matches.players(id));
  }

  /** Called by the game server when it is stopped mid-match. Safe to retry. */
  @PostMapping("/matches/{id}/interrupted")
  public MatchResponse interrupted(@PathVariable UUID id) {
    return MatchResponse.from(matches.interrupt(id), matches.players(id));
  }

  @GetMapping("/ratings/top")
  public List<RatingEntry> topRatings(
      @RequestParam(defaultValue = "10") @Min(1) @Max(100) int limit) {
    return matches.topRatings(limit);
  }
}
