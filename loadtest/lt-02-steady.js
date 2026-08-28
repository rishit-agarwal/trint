// LT-02 -- Steady state. 500 msg/s for 15 minutes.
//
// The headline sustained-throughput number, and the load every chaos experiment
// runs under. Fifteen minutes rather than two because the interesting failures
// are the ones that need time: heap growth, connection-pool exhaustion, and
// consumer lag that creeps rather than spikes.
//
// Pass: e2e p99 < 500ms, lag stable, completion ratio 1.0.

import http from 'k6/http';
import { check } from 'k6';
import { payload, jsonHeaders } from './lib/fixtures.js';

const TARGET = __ENV.TARGET || 'http://replay-producer:8081';
const RATE = Number(__ENV.RATE || 500);

export const options = {
  scenarios: {
    steady: {
      // constant-arrival-rate, NOT constant-VUs. An open model keeps sending at
      // the target rate even when the system slows down, which is what actually
      // reveals a throughput ceiling. A closed model would throttle itself to
      // match the system and quietly report that everything is fine.
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: __ENV.DURATION || '15m',
      preAllocatedVUs: 100,
      maxVUs: 500,
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.001'],
    http_req_duration: ['p(95)<300', 'p(99)<500'],
  },
};

export default function () {
  const res = http.post(`${TARGET}/ingest`, payload(__ITER, __VU), jsonHeaders);
  check(res, { 'accepted': (r) => r.status === 202 });
}
