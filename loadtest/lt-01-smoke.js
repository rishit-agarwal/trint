// LT-01 -- Smoke. 10 msg/s for 2 minutes.
//
// A wiring check, run before any measurement. Its purpose is to fail fast and
// cheaply when something is misconfigured, so that a 15-minute steady-state run
// is never wasted discovering that the schema registry URL was wrong.
//
// Pass: completion ratio 1.0, zero errors.

import http from 'k6/http';
import { check } from 'k6';
import { payload, jsonHeaders } from './lib/fixtures.js';

const TARGET = __ENV.TARGET || 'http://replay-producer:8081';

export const options = {
  scenarios: {
    smoke: {
      executor: 'constant-arrival-rate',
      rate: 10,
      timeUnit: '1s',
      duration: '2m',
      preAllocatedVUs: 5,
      maxVUs: 20,
    },
  },
  thresholds: {
    // Zero tolerance. This is a wiring check; any failure means stop.
    http_req_failed: ['rate==0'],
    http_req_duration: ['p(99)<1000'],
  },
};

export default function () {
  const res = http.post(`${TARGET}/ingest`, payload(__ITER, __VU), jsonHeaders);
  check(res, { 'accepted': (r) => r.status === 202 });
}
