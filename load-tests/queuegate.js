import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import http from 'k6/http';

const mode = __ENV.WORKLOAD || 'baseline';
const base = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/$/, '');
const participants = Number(__ENV.PARTICIPANTS || (mode === 'burst' ? 200 : mode === 'confirm' ? 5 : 24));
const password = 'LocalBenchmark2026!';
const percentiles = ['avg', 'min', 'med', 'max', 'p(50)', 'p(95)', 'p(99)'];
const workloadLatency = new Trend('workload_latency', true);
const workloadRequests = new Counter('workload_requests');
const workloadFailures = new Rate('workload_failures');
const admissionDelay = new Trend('admission_delay', true);

const workloads = {
  baseline: {
    executor: 'constant-arrival-rate',
    rate: Number(__ENV.BASELINE_RPS || 5),
    timeUnit: '1s',
    duration: __ENV.BASELINE_DURATION || '30s',
    preAllocatedVUs: participants,
    maxVUs: participants,
  },
  burst: { executor: 'per-vu-iterations', vus: participants, iterations: 1, maxDuration: '30s' },
  sustained: {
    executor: 'ramping-arrival-rate',
    startRate: 5,
    timeUnit: '1s',
    preAllocatedVUs: participants,
    maxVUs: participants,
    stages: [
      { duration: __ENV.INCREASE_DURATION || '10s', target: 12 },
      { duration: __ENV.STEP_DURATION || '2m', target: 12 },
      { duration: __ENV.INCREASE_DURATION || '10s', target: 32 },
      { duration: __ENV.STEP_DURATION || '2m', target: 32 },
    ],
  },
  confirm: { executor: 'per-vu-iterations', vus: 25, iterations: 1, maxDuration: '30s' },
};

export const options = {
  setupTimeout: '5m',
  teardownTimeout: '1m',
  discardResponseBodies: false,
  scenarios: { [mode]: workloads[mode] },
  summaryTrendStats: percentiles,
  thresholds: { checks: ['rate==1'], workload_failures: ['rate==0'], dropped_iterations: ['count==0'] },
};

function request(method, path, payload, params = {}) {
  return http.request(method, base + path, payload === undefined ? null : JSON.stringify(payload), {
    ...params,
    headers: { ...(payload === undefined ? {} : { 'Content-Type': 'application/json' }), ...params.headers },
    tags: { name: params.name || path, ...params.tags },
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

function captureSession(token) {
  return { cookies: http.cookieJar().cookiesForURL(base + '/api/events'), token };
}

function authenticate(email, secret, register) {
  http.cookieJar().clear(base);
  const payload = { email, password: secret };
  const path = register ? '/api/auth/register' : '/api/auth/login';
  const result = expect(request('POST', path, payload, { headers: csrfHeaders(csrf()) }), [200, 201], path);
  const authenticated = captureSession(csrf());
  // A registration implementation may create the account without signing it in.
  if (register && !Object.keys(authenticated.cookies).length) {
    return authenticate(email, secret, false);
  }
  if (!result.json('id')) {
    throw new Error(`Authentication response for ${path} has no identity`);
  }
  return authenticated;
}

function cookies(session) {
  return Object.fromEntries(Object.entries(session.cookies).map(([name, values]) => [name, values[0]]));
}

function restoreSession(session) {
  const jar = http.cookieJar();
  jar.clear(base);
  for (const [name, value] of Object.entries(cookies(session))) {
    jar.set(base, name, value, { path: '/' });
  }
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

function observe(response, succeeded, operation) {
  const tags = { operation };
  workloadRequests.add(1, { ...tags, status: String(response.status) });
  workloadLatency.add(response.timings.duration, tags);
  workloadFailures.add(!succeeded, tags);
  check(response, { [`${operation} succeeds`]: () => succeeded });
}

function createEvent(marker) {
  const organizer = authenticate(__ENV.ORGANIZER_EMAIL, __ENV.ORGANIZER_PASSWORD, false);
  const opensAt = new Date(Date.now() - 1000).toISOString();
  const futureOccurrence = new Date(Date.now() + 86400000).toISOString();
  const event = expect(request('POST', '/api/events', {
    name: marker,
    capacity: mode === 'confirm' ? 5 : participants,
    opensAt,
    eventAt: futureOccurrence,
    holdDurationSeconds: mode === 'baseline' || mode === 'sustained' ? 30 : 180,
  }, { headers: csrfHeaders(organizer.token) }), [200, 201], 'Create benchmark event').json();

  expect(request('POST', `/api/events/${event.id}/publish`, undefined, {
    name: 'POST /api/events/:id/publish', headers: csrfHeaders(organizer.token),
  }), [200, 201, 204], 'Publish benchmark event');
  return event;
}

export function setup() {
  const marker = `Benchmark ${mode} ${Date.now()}`;
  const event = createEvent(marker);
  const sessions = Array.from({ length: participants }, (_, index) => {
    const email = `k6.${mode}.${Date.now()}.${index}@queuegate.test`;
    return authenticate(email, password, true);
  });
  const holds = [];
  if (mode === 'confirm' || mode === 'baseline' || mode === 'sustained') {
    const joins = sessions.map((session) => {
      restoreSession(session);
      expect(join(event.id, session), [200, 201, 202, 204], 'Seed waiting room');
      return Date.now();
    });
    const deadline = Date.now() + 30000;
    let outstanding = sessions.map((_, index) => index);
    while (outstanding.length && Date.now() < deadline) {
      outstanding = outstanding.filter((index) => {
        restoreSession(sessions[index]);
        const snapshot = expect(status(event.id), [200], 'Wait for admission').json();
        if (snapshot.state !== 'ADMITTED' || !snapshot.holdId) {
          return true;
        }
        holds[index] = snapshot.holdId;
        admissionDelay.add(Date.now() - joins[index]);
        return false;
      });
      if (outstanding.length) {
        sleep(0.25);
      }
    }
    if (outstanding.length) {
      throw new Error(`${outstanding.length} participants were not admitted during setup`);
    }
  }
  console.log(JSON.stringify({ type: 'benchmark-event', mode, eventId: event.id, eventName: event.name, participants }));
  return { eventId: event.id, sessions, holds };
}

export default function (data) {
  const index = mode === 'baseline' || mode === 'sustained'
    ? exec.scenario.iterationInTest % participants
    : (exec.vu.idInTest - 1) % participants;
  const session = data.sessions[index];
  restoreSession(session);
  if (mode === 'burst') {
    const response = join(data.eventId, session);
    observe(response, [200, 201, 202, 204].includes(response.status), 'join');
  } else if (mode === 'confirm') {
    const holdId = data.holds[index];
    const response = request('POST', `/api/holds/${holdId}/confirm`, undefined, {
      name: 'POST /api/holds/:id/confirm',
      headers: { ...csrfHeaders(session.token), 'Idempotency-Key': `k6-confirm-${holdId}` },
    });
    const succeeded = [200, 201].includes(response.status) && Boolean(response.json('id'));
    observe(response, succeeded, 'confirm');
  } else {
    const response = status(data.eventId);
    observe(response, response.status === 200 && Boolean(response.json('state')), 'status');
  }
}

export function teardown(data) {
  const deadline = Date.now() + 45000;
  let snapshots;
  do {
    snapshots = data.sessions.map((session) => {
      restoreSession(session);
      return expect(status(data.eventId), [200], 'Read final participant state').json();
    });
    if (mode === 'burst' && snapshots.some(({ state }) => state === 'WAITING')) {
      sleep(0.5);
    } else {
      break;
    }
  } while (Date.now() < deadline);
  const stateCounts = snapshots.reduce((counts, { state }) => ({
    ...counts, [state]: (counts[state] || 0) + 1,
  }), {});
  const bookingIds = snapshots.map(({ bookingId }) => bookingId).filter(Boolean);
  if (mode === 'confirm') {
    check(bookingIds, {
      'five participants have unique durable bookings': (ids) => ids.length === 5 && new Set(ids).size === 5,
    });
  } else if (mode === 'burst') {
    check(stateCounts, {
      'every participant has a durable hold after the burst': (counts) => counts.ADMITTED === participants,
    });
  }
  const event = expect(request('GET', `/api/events/${data.eventId}`), [200], 'Read final event').json();
  check(event, {
    'event capacity and counts remain consistent': (row) => row.heldCount >= 0 &&
      row.bookedCount >= 0 &&
      row.heldCount + row.bookedCount <= row.capacity &&
      row.available === row.capacity - row.heldCount - row.bookedCount,
  });
  console.log(JSON.stringify({ type: 'benchmark-invariants', mode, eventId: data.eventId, stateCounts,
    capacity: event.capacity, held: event.heldCount, booked: event.bookedCount, available: event.available,
    observedAt: new Date().toISOString() }));
}
