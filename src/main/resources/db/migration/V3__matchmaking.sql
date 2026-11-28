-- Skill ratings, matchmaking tickets and matches.

CREATE TABLE player_ratings (
  player_id       UUID PRIMARY KEY REFERENCES players(id),
  rating          DOUBLE PRECISION NOT NULL DEFAULT 1500,
  matches_played  INTEGER NOT NULL DEFAULT 0,
  updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_ratings_rating ON player_ratings(rating DESC);

CREATE TABLE matches (
  id                   UUID PRIMARY KEY,
  region               VARCHAR(32) NOT NULL,
  status               VARCHAR(16) NOT NULL
                         CHECK (status IN ('ALLOCATING','ACTIVE','COMPLETED','INTERRUPTED','FAILED')),
  rating_spread        DOUBLE PRECISION NOT NULL,
  server_name          VARCHAR(253),
  server_address       VARCHAR(64),
  server_port          INTEGER,
  server_build         VARCHAR(64),
  allocation_attempts  INTEGER NOT NULL DEFAULT 0,
  next_attempt_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  winning_team         SMALLINT,
  created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
  started_at           TIMESTAMPTZ,
  ended_at             TIMESTAMPTZ
);
CREATE INDEX idx_matches_allocating ON matches(next_attempt_at) WHERE status = 'ALLOCATING';
CREATE INDEX idx_matches_ended ON matches(ended_at);

CREATE TABLE match_tickets (
  id          UUID PRIMARY KEY,
  player_id   UUID NOT NULL REFERENCES players(id),
  region      VARCHAR(32) NOT NULL,
  status      VARCHAR(16) NOT NULL CHECK (status IN ('SEARCHING','MATCHED','CANCELLED')),
  rating      DOUBLE PRECISION NOT NULL,   -- snapshot when the player queued
  match_id    UUID REFERENCES matches(id),
  team        SMALLINT,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  matched_at  TIMESTAMPTZ
);
CREATE INDEX idx_tickets_searching ON match_tickets(region, created_at) WHERE status = 'SEARCHING';
CREATE INDEX idx_tickets_match ON match_tickets(match_id);
CREATE INDEX idx_tickets_matched_at ON match_tickets(matched_at);
-- A player can hold one searching ticket at a time. The database enforces it, so two concurrent
-- "find match" clicks can't both get in.
CREATE UNIQUE INDEX uq_tickets_one_searching ON match_tickets(player_id) WHERE status = 'SEARCHING';
