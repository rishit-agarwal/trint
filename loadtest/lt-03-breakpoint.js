// LT-03 -- Ramp to breakpoint. +250 msg/s every 2 minutes.
//
// BREAKPOINT DEFINITION, stated precisely because "it broke" is not a
// measurement: the breakpoint is the lowest ingest rate at which consumer lag
// increases MONOTONICALLY FOR 3 CONSECUTIVE MINUTES -- that is, the system is no
// longer draining as fast as it fills.
//
// It is NOT the rate at which something crashes. A system can be well past its
// useful capacity while still returning 202s, because the HTTP layer accepts
// faster than the consumers drain; queue depth is the honest signal, and it
// lives in Kafka rather than in k6.
//
// So k6 cannot decide the answer on its own. Read it from the consumer-lag panel
// on dashboard 2, or from scripts/find-breakpoint.sh.

import http from 'k6/http';
import { check } from 'k6';
import { payload, jsonHeaders } from './lib/fixtures.js';

const TARGET = __ENV.TARGET || 'http://replay-producer:8081';
const STEP = Number(__ENV.STEP || 250);
const STAGE = __ENV.STAGE_DURATION || '2m';
const STEPS = Number(__ENV.STEPS || 8);

const stages = [];
for (let i = 1; i <= STEPS; i++) {
  stages.push({ target: STEP * i, duration: '10s' });   // ramp
  stages.push({ target: STEP * i, duration: STAGE });   // hold and observe
}

export const options = {
  scenarios: {
    ramp: {
      executor: 'ramping-arrival-rate',
      startRate: STEP,
      timeUnit: '1s',
      preAllocatedVUs: 200,
      maxVUs: 2000,
      stages: stages,
    },
  },
  // No pass/fail thresholds. The point of this run is to find the ceiling, so
  // failing the run when the ceiling is reached would be self-defeating.
  thresholds: {},
};

export default function () {
  const res = http.post(`${TARGET}/ingest`, payload(__ITER, __VU), jsonHeaders);
  check(res, { 'accepted': (r) => r.status === 202 });
}
