// LT-05 -- Soak. 60% of breakpoint for 2 hours.
//
// Leak and drift detection. Everything else in this suite runs long enough to
// measure throughput; this one runs long enough to expose the failures that only
// appear with time -- a heap that grows a little each cycle, a connection pool
// that leaks under an error path, a latency percentile that creeps.
//
// 60% of breakpoint, not 100%: the point is sustained normal operation, and a
// system pinned at its ceiling for two hours is testing something else.
//
// Pass: heap after GC flat within 10%, p99 drift < 20%, zero errors.

import http from 'k6/http';
import { check } from 'k6';
import { payload, jsonHeaders } from './lib/fixtures.js';

const TARGET = __ENV.TARGET || 'http://replay-producer:8081';
const RATE = Number(__ENV.RATE || 300);

export const options = {
  scenarios: {
    soak: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: __ENV.DURATION || '2h',
      preAllocatedVUs: 100,
      maxVUs: 400,
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.001'],
    // Compared against the LT-02 baseline afterwards; drift is the finding, and
    // a single absolute threshold would not detect it.
    http_req_duration: ['p(99)<1000'],
  },
};

export default function () {
  const res = http.post(`${TARGET}/ingest`, payload(__ITER, __VU), jsonHeaders);
  check(res, { 'accepted': (r) => r.status === 202 });
}
