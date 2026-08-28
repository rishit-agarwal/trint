// LT-04 -- Spike. 10x baseline for 60 seconds, then back.
//
// Tests burst absorption and, more importantly, RECOVERY. The number that
// matters is not whether the spike is survived -- Kafka will buffer it -- but
// time-to-drain afterwards. A system that absorbs a spike and then takes twenty
// minutes to catch up has a real problem that a throughput average hides.
//
// Pass: no DLQ, no data loss; record time-to-drain from the lag panel.

import http from 'k6/http';
import { check } from 'k6';
import { payload, jsonHeaders } from './lib/fixtures.js';

const TARGET = __ENV.TARGET || 'http://replay-producer:8081';
const BASE = Number(__ENV.BASE_RATE || 200);

export const options = {
  scenarios: {
    spike: {
      executor: 'ramping-arrival-rate',
      startRate: BASE,
      timeUnit: '1s',
      preAllocatedVUs: 200,
      maxVUs: 2000,
      stages: [
        { target: BASE, duration: '2m' },       // establish baseline
        { target: BASE * 10, duration: '5s' },  // near-instant spike
        { target: BASE * 10, duration: '1m' },
        { target: BASE, duration: '5s' },       // and back
        { target: BASE, duration: '5m' },       // watch it drain
      ],
    },
  },
  thresholds: {
    // Errors are not acceptable even during the spike. Slow is fine; losing a
    // transaction is not.
    http_req_failed: ['rate<0.01'],
  },
};

export default function () {
  const res = http.post(`${TARGET}/ingest`, payload(__ITER, __VU), jsonHeaders);
  check(res, { 'accepted': (r) => r.status === 202 });
}
