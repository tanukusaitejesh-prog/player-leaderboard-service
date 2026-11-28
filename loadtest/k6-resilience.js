// Constant-rate traffic used while CI disrupts the cluster (scripts/k8s/experiment.sh).
// Unlike k6-leaderboard.js it never fails on thresholds: it records what happened and the
// workflow decides which experiments are gates.
//
// Env: BASE_URL, RATE (requests/s), DURATION (e.g. 120s), PLAYERS, LABEL, OUT (summary dir).
// Prints LOAD_STARTED when setup is done so the runner can time the disruption from it.
import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:30080';
const RATE = Number(__ENV.RATE || 100);
const DURATION = __ENV.DURATION || '120s';
const PLAYERS = Number(__ENV.PLAYERS || 100);
const LABEL = __ENV.LABEL || 'run';
const OUT = __ENV.OUT || '/out';

// Only requests from the load phase are counted, not the setup requests.
const requests = new Counter('load_requests');
const failures = new Counter('load_failures');
const connectionErrors = new Counter('load_errors_connection');
const serverErrors = new Counter('load_errors_5xx');
const otherErrors = new Counter('load_errors_other');
const latency = new Trend('load_latency', true);

export const options = {
  setupTimeout: '3m',
  summaryTrendStats: ['avg', 'med', 'max', 'p(95)', 'p(99)'],
  scenarios: {
    load: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 50,
      maxVUs: 400,
    },
  },
};

const PARAMS = { headers: { 'Content-Type': 'application/json' }, timeout: '10s' };

function post(path, body, extraHeaders) {
  return http.post(`${BASE_URL}${path}`, JSON.stringify(body), {
    ...PARAMS,
    headers: { ...PARAMS.headers, ...extraHeaders },
  });
}

export function setup() {
  const stamp = `${Date.now() % 1000000}${Math.floor(Math.random() * 1000)}`;
  const gameId = `res-${stamp}`;
  const players = [];
  for (let i = 0; i < PLAYERS; i++) {
    const player = post('/api/v1/players', { username: `r${stamp}_${i}` });
    if (player.status !== 201) exec.test.abort(`player: ${player.status} ${player.body}`);
    const playerId = player.json('id');
    const session = post('/api/v1/sessions', { playerId, gameId });
    if (session.status !== 201) exec.test.abort(`session: ${session.status} ${session.body}`);
    const sessionId = session.json('id');
    post('/api/v1/scores', { playerId, sessionId, points: i }, { 'Idempotency-Key': `seed-${sessionId}` });
    players.push({ playerId, sessionId });
  }
  const last = players[players.length - 1];
  for (let waited = 0; waited < 120; waited++) {
    const r = http.get(`${BASE_URL}/api/v1/leaderboards/${gameId}/players/${last.playerId}`, PARAMS);
    if (r.status === 200) {
      console.log('LOAD_STARTED');
      return { gameId, players };
    }
    sleep(1);
  }
  exec.test.abort('seed scores did not reach the board');
}

function record(res, expected) {
  requests.add(1);
  latency.add(res.timings.duration);
  if (res.status === expected) return;
  failures.add(1);
  if (res.status === 0) connectionErrors.add(1);
  else if (res.status >= 500) serverErrors.add(1);
  else otherErrors.add(1);
}

export default function (data) {
  const roll = Math.random();
  const p = data.players[Math.floor(Math.random() * data.players.length)];
  if (roll < 0.45) {
    record(http.get(`${BASE_URL}/api/v1/leaderboards/${data.gameId}/top?limit=10`, PARAMS), 200);
  } else if (roll < 0.9) {
    record(http.get(`${BASE_URL}/api/v1/leaderboards/${data.gameId}/players/${p.playerId}`, PARAMS), 200);
  } else {
    const key = `${exec.vu.idInTest}-${exec.scenario.iterationInTest}-${Date.now()}`;
    const res = post(
      '/api/v1/scores',
      { playerId: p.playerId, sessionId: p.sessionId, points: Math.floor(Math.random() * 1000000) },
      { 'Idempotency-Key': key },
    );
    record(res, 201);
  }
}

export function handleSummary(data) {
  const m = data.metrics;
  const v = (name, key) => (m[name] && m[name].values[key]) || 0;
  const total = v('load_requests', 'count');
  const failed = v('load_failures', 'count');
  const result = {
    label: LABEL,
    targetRatePerSecond: RATE,
    duration: DURATION,
    requests: total,
    failed,
    failedPercent: total ? Number(((100 * failed) / total).toFixed(4)) : 0,
    connectionErrors: v('load_errors_connection', 'count'),
    serverErrors: v('load_errors_5xx', 'count'),
    otherErrors: v('load_errors_other', 'count'),
    droppedIterations: v('dropped_iterations', 'count'),
    latencyMs: {
      p50: Number(v('load_latency', 'med').toFixed(2)),
      p95: Number(v('load_latency', 'p(95)').toFixed(2)),
      p99: Number(v('load_latency', 'p(99)').toFixed(2)),
      max: Number(v('load_latency', 'max').toFixed(2)),
    },
  };
  const json = `${JSON.stringify(result, null, 2)}\n`;
  return { [`${OUT}/${LABEL}.json`]: json, stdout: json };
}
