package dev.tejesh.leaderboard.matchmaking;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs a matching pass for every region a few times a second. */
@Component
public class MatchmakingScheduler {

  private static final Logger log = LoggerFactory.getLogger(MatchmakingScheduler.class);

  private final MatchmakingService matchmaking;
  private final List<String> regions;

  public MatchmakingScheduler(
      MatchmakingService matchmaking, @Value("${matchmaking.regions:eu,na}") List<String> regions) {
    this.matchmaking = matchmaking;
    this.regions = regions;
  }

  @Scheduled(fixedDelayString = "${matchmaking.tick-ms:250}")
  public void tick() {
    for (String region : regions) {
      try {
        matchmaking.runMatching(region);
      } catch (RuntimeException e) {
        log.warn("matching pass for {} failed: {}", region, e.getMessage());
      }
    }
  }
}
