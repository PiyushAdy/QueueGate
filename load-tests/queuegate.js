import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import http from 'k6/http';

const mode = __ENV.WORKLOAD || 'baseline';
const base = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/$/, '');
const password = 'LocalBenchmark2026!';
const statusUsers = 96;
const holdsToConfirm = 5;
const chaosJoiners = 30;
const burstUsers = { burst_200: 200, burst_1000: 1000 };
const stepDuration = __ENV.STEP_DURATION || '2m';

const workloadLatency = new Trend('workload_latency', true);
const workloadRequests = new Counter('workload_requests');
const workloadFailures = new Rate('workload_failures');
const failoverRetries = new Counter('failover_retries');

function arrival(rate, duration, startTime = '0s', vus = 96) {
  return {
    executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration, startTime,
    preAllocatedVUs: vus, maxVUs: vus,
  };
}

function concurrent(vus, startTime = '0s') {
  return { executor: 'per-vu-iterations', vus, iterations: 1, maxDuration: '45s', startTime };
}

const workloads = {
  baseline: { baseline: arrival(Number(__ENV.BASELINE_RPS || 5), __ENV.BASELINE_DURATION || '30s', '0s', 12) },
  burst: { burst_200: concurrent(burstUsers.burst_200), burst_1000: concurrent(burstUsers.burst_1000, '5s') },
  sustained: { status_200: arrival(200, stepDuration), status_240: arrival(240, stepDuration, stepDuration) },
  confirm: { confirm: concurrent(50) },
  chaos: { chaos_join: concurrent(chaosJoiners), chaos_confirm: arrival(10, '45s', '0s', 12) },
};

export const options = {
  setupTimeout: '10m',
  teardownTimeout: '5m',
  scenarios: workloads[mode],
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(50)', 'p(95)', 'p(99)'],
  thresholds: { checks: ['rate==1'], workload_failures: ['rate==0'], dropped_iterations: ['count==0'] },
};

function request(method, path, payload, params = {}) {
  return http.request(method, base + path, payload === undefined ? null : JSON.stringify(payload), {
    timeout: '10s',
    ...params,
    headers: { ...(payload === undefined ? {} : { 'Content-Type': 'application/json' }), ...params.headers },
    tags: { name: params.name || path },
  });
}

function expect(response, statuses, action) {
  if (!statuses.includes(response.status)) {
    throw new Error(`${action} received HTTP ${response.status}: ${response.body}`);
  }
  return response;
}

function csrf() {
  return expect(request('GET', '/api/auth/csrf'), [200], 'Read CSRF token').json();
}

function csrfHeaders(token) {
  return { [token.headerName]: token.token };
}

function authenticate(email, secret, path, needsCsrf) {
  const jar = http.cookieJar();
  jar.clear(base);
  const result = expect(request('POST', path, { email, password: secret },
    { headers: csrfHeaders(csrf()) }), [200], path);
  const id = result.json('id');
  const cookie = jar.cookiesForURL(base + '/api/events').QUEUEGATE_SESSION?.[0];
  if (!id || !cookie) {
    throw new Error(`Authentication response for ${path} lacks an identity or session cookie`);
  }
  return { id, cookie, token: needsCsrf ? csrf() : null };
}

function restoreSession(session) {
  const jar = http.cookieJar();
  jar.clear(base);
  jar.set(base, 'QUEUEGATE_SESSION', session.cookie, { path: '/' });
}

function join(eventId, session) {
  return request('POST', `/api/events/${eventId}/queue`, undefined, {
    name: 'POST /api/events/:id/queue', headers: csrfHeaders(session.token),
  });
}

function status(eventId) {
  return request('GET', `/api/events/${eventId}/me`, undefined, {
    name: 'GET /api/events/:id/me',
  });
}

function confirm(holdId, session, key = `k6-confirm-${holdId}`) {
  return request('POST', `/api/holds/${holdId}/confirm`, undefined, {
    name: 'POST /api/holds/:id/confirm',
    headers: { ...csrfHeaders(session.token), 'Idempotency-Key': key },
  });
}

function observe(started, response, succeeded, operation) {
  const tags = { operation };
  workloadRequests.add(1, { ...tags, status: String(response.status), success: String(succeeded) });
  workloadLatency.add(mode === 'chaos' ? Date.now() - started : response.timings.duration, tags);
  workloadFailures.add(!succeeded, tags);
  check(response, { [`${operation} succeeds`]: () => succeeded });
  if (!succeeded) {
    console.error(`${operation} failed with HTTP ${response.status}: ${response.body}`);
  }
}

function withFailoverRetry(operation) {
  let response = operation();
  for (let attempt = 0; attempt < 3 && [0, 502, 503, 504].includes(response.status); attempt++) {
    failoverRetries.add(1);
    sleep(0.2);
    response = operation();
  }
  return response;
}

function createGroup(name, participants, needsCsrf = true) {
  const organizer = authenticate(__ENV.ORGANIZER_EMAIL, __ENV.ORGANIZER_PASSWORD, '/api/auth/login', true);
  const marker = `Benchmark ${name} ${Date.now()}`;
  const event = expect(request('POST', '/api/events', {
    name: marker,
    capacity: participants,
    opensAt: new Date(Date.now() - 1000).toISOString(),
    eventAt: new Date(Date.now() + 86400000).toISOString(),
    holdDurationSeconds: 900,
  }, { headers: csrfHeaders(organizer.token) }), [200, 201], 'Create benchmark event').json();

  expect(request('POST', `/api/events/${event.id}/publish`, undefined, {
    name: 'POST /api/events/:id/publish', headers: csrfHeaders(organizer.token),
  }), [200, 201, 204], 'Publish benchmark event');

  const sessions = Array.from({ length: participants }, (_, index) => authenticate(
    `k6.${name}.${event.id}.${index}@queuegate.test`, password, '/api/auth/register', true,
  ));
  const group = { eventId: event.id, sessions };
  console.log(JSON.stringify({ type: 'benchmark-event', name, eventId: event.id, participants }));
  if (!needsCsrf) {
    seedHolds(group);
    for (const session of sessions) {
      session.token = null;
    }
  }
  return group;
}

function snapshots(group) {
  return group.sessions.map((session) => {
    restoreSession(session);
    return expect(status(group.eventId), [200], 'Read participant status').json();
  });
}

function waitForHolds(group, seconds) {
  const results = new Array(group.sessions.length);
  const deadline = Date.now() + seconds * 1000;
  let pending = group.sessions.map((_, index) => index);
  while (pending.length && Date.now() < deadline) {
    pending = pending.filter((index) => {
      restoreSession(group.sessions[index]);
      const state = expect(status(group.eventId), [200], 'Wait for admission').json();
      if (state.state !== 'ADMITTED' || !state.holdId) return true;
      results[index] = state.holdId;
      return false;
    });
    if (pending.length) sleep(1);
  }
  if (pending.length) throw new Error(`${pending.length} participants were not admitted to ${group.eventId}`);
  return results;
}

function seedHolds(group) {
  for (const session of group.sessions) {
    restoreSession(session);
    expect(join(group.eventId, session), [200], 'Seed waiting room');
  }
  group.holds = waitForHolds(group, 45);
}

export function setup() {
  if (mode === 'burst') {
    return { groups: Object.fromEntries(Object.entries(burstUsers).map(([name, count]) =>
      [name, createGroup(name, count)])) };
  }
  if (mode === 'confirm' || mode === 'chaos') {
    const group = createGroup(mode, holdsToConfirm);
    seedHolds(group);
    const queue = mode === 'chaos' ? createGroup('chaos-joins', chaosJoiners) : null;
    return { group, queue };
  }
  return { group: createGroup(mode, mode === 'baseline' ? 24 : statusUsers, false) };
}

export default function (data) {
  const scenario = exec.scenario.name;
  const iteration = exec.scenario.iterationInTest;
  const group = mode === 'burst' ? data.groups[scenario] : scenario === 'chaos_join' ? data.queue : data.group;
  const index = iteration % group.sessions.length;
  const session = group.sessions[index];
  restoreSession(session);

  if (mode === 'burst' || scenario === 'chaos_join') {
    if (scenario === 'chaos_join') {
      const scheduled = exec.scenario.startTime + index * 500;
      sleep(Math.max(0, (scheduled - Date.now()) / 1000));
    }
    const started = Date.now();
    const response = mode === 'chaos' ? withFailoverRetry(() => join(group.eventId, session))
      : join(group.eventId, session);
    observe(started, response, response.status === 200, 'join');
  } else if (mode === 'confirm' || scenario === 'chaos_confirm') {
    const holdId = group.holds[index];
    const started = Date.now();
    const response = mode === 'chaos' ? withFailoverRetry(() => confirm(holdId, session))
      : confirm(holdId, session);
    const receipt = response.status === 200 && response.json('id');
    observe(started, response, Boolean(receipt), 'confirm');
    if (receipt) {
      console.log(JSON.stringify({ type: 'benchmark-receipt', at: Date.now(), holdId, receipt }));
    }
  } else {
    const started = Date.now();
    const response = status(group.eventId);
    observe(started, response, response.status === 200 && response.json('state') === 'ADMITTED', 'status');
  }
}

function verifyBookings(group) {
  const states = snapshots(group);
  const bookingIds = states.map(({ bookingId }) => bookingId);
  check(bookingIds, {
    'five participants have unique durable bookings': (ids) => ids.every(Boolean) && new Set(ids).size === 5,
  });
  for (const [index, session] of group.sessions.entries()) {
    restoreSession(session);
    const holdId = group.holds[index];
    const bookingId = bookingIds[index];
    const sameKey = expect(confirm(holdId, session), [200], 'Retry confirmation').json('id');
    const newKey = expect(confirm(holdId, session, `k6-recovery-${holdId}`), [200], 'Recover with new key').json('id');
    const receipt = expect(request('GET', `/api/bookings/${bookingId}`), [200], 'Read receipt').json('id');
    check(bookingId, { 'same-key retry, new-key retry and receipt agree': (id) =>
      id === sameKey && id === newKey && id === receipt });
  }
}

export function teardown(data) {
  if (mode === 'burst') {
    for (const group of Object.values(data.groups)) {
      waitForHolds(group, 170);
    }
  } else if (mode === 'confirm' || mode === 'chaos') {
    verifyBookings(data.group);
    if (data.queue) waitForHolds(data.queue, 35);
  }
}
