// LT-06 -- Scale-out. Breakpoint load with fraud-scoring at 1 then 3 replicas.
//
// Demonstrates partition-based horizontal scaling. Run this at a fixed rate,
// then scale the scoring service mid-run:
//
//   docker compose up -d --scale fraud-scoring-service=3
//
// Two things to record, and the second is the more honest one:
//
//  1. Throughput increases -- sub-linearly, because the ledger and Postgres do
//     not scale with it, and because six partitions cap useful parallelism at
//     six consumers regardless of how many replicas exist.
//  2. THE REBALANCE PAUSE. Adding a consumer triggers a group rebalance, during
//     which consumption stops entirely. It shows up as a lag spike and a latency
//     step. Reporting the throughput gain without the pause would be a partial
//     truth -- scaling out is not free, and the cost is visible right here.

import http from 'k6/http';
import { check } from 'k6';
import { payload, jsonHeaders } from './lib/fixtures.js';

const TARGET = __ENV.TARGET || 'http://replay-producer:8081';
const RATE = Number(__ENV.RATE || 600);

export const options = {
  scenarios: {
    scaleout: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: __ENV.DURATION || '10m',
      preAllocatedVUs: 150,
      maxVUs: 800,
    },
  },
  thresholds: {},
};

export default function () {
  const res = http.post(`${TARGET}/ingest`, payload(__ITER, __VU), jsonHeaders);
  check(res, { 'accepted': (r) => r.status === 202 });
}
