package dev.tejesh.leaderboard.matchmaking;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Match;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.MatchStatus;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.RatingEntry;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Stats;
import dev.tejesh.leaderboard.matchmaking.MatchmakingStore.Ticket;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(MatchmakingController.class)
class MatchmakingControllerTest {

  @Autowired private MockMvc mvc;
  @MockitoBean private MatchmakingService matchmaking;
  @MockitoBean private MatchService matches;

  @Test
  void enqueueReturns201() throws Exception {
    UUID player = UUID.randomUUID();
    when(matchmaking.enqueue(player, "eu"))
        .thenReturn(
            new Ticket(
                UUID.randomUUID(),
                player,
                "eu",
                "SEARCHING",
                1500,
                null,
                null,
                Instant.EPOCH,
                null));

    mvc.perform(
            post("/api/v1/matchmaking/tickets")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"playerId\":\"" + player + "\",\"region\":\"eu\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("SEARCHING"));
  }

  @Test
  void unknownRegionIs400() throws Exception {
    mvc.perform(
            post("/api/v1/matchmaking/tickets")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"playerId\":\"" + UUID.randomUUID() + "\",\"region\":\"mars\"}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void ticketAndCancel() throws Exception {
    UUID id = UUID.randomUUID();
    when(matchmaking.ticket(id))
        .thenReturn(
            new Ticket(
                id,
                UUID.randomUUID(),
                "na",
                "MATCHED",
                1500,
                UUID.randomUUID(),
                1,
                Instant.EPOCH,
                Instant.EPOCH));
    mvc.perform(get("/api/v1/matchmaking/tickets/" + id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.team").value(1));
    mvc.perform(delete("/api/v1/matchmaking/tickets/" + id)).andExpect(status().isNoContent());
  }

  @Test
  void resultValidatesTheTeam() throws Exception {
    mvc.perform(
            post("/api/v1/matches/" + UUID.randomUUID() + "/result")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"winningTeam\":3}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void resultAndInterruptReturnTheMatch() throws Exception {
    UUID id = UUID.randomUUID();
    Match done =
        new Match(
            id,
            "eu",
            MatchStatus.COMPLETED,
            40,
            "gs",
            "10.0.0.1",
            7654,
            "abc",
            1,
            0,
            Instant.EPOCH,
            Instant.EPOCH,
            Instant.EPOCH);
    when(matches.complete(id, 0)).thenReturn(done);
    when(matches.interrupt(id)).thenReturn(done);
    when(matches.get(id)).thenReturn(done);
    when(matches.players(id)).thenReturn(List.of());

    mvc.perform(
            post("/api/v1/matches/" + id + "/result")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"winningTeam\":0}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.server.name").value("gs"));
    mvc.perform(post("/api/v1/matches/" + id + "/interrupted")).andExpect(status().isOk());
    mvc.perform(get("/api/v1/matches/" + id)).andExpect(jsonPath("$.status").value("COMPLETED"));
  }

  @Test
  void statsAndTopRatings() throws Exception {
    when(matches.stats(any()))
        .thenReturn(new Stats(10, 2, 1, 6, 1, 0, 4, 40, 1.5, 4.0, 9.0, 120, 300, 30, 0.8));
    when(matches.topRatings(5))
        .thenReturn(List.of(new RatingEntry(UUID.randomUUID(), "neo", 1700, 12)));

    mvc.perform(get("/api/v1/matchmaking/stats").param("since", "2027-01-04T10:00:00Z"))
        .andExpect(jsonPath("$.matchesInterrupted").value(1))
        .andExpect(jsonPath("$.ratingSkillCorrelation").value(0.8));
    mvc.perform(get("/api/v1/ratings/top").param("limit", "5"))
        .andExpect(jsonPath("$[0].username").value("neo"));
  }
}
