// Shared payload generation for the k6 scenarios.
//
// Payloads are drawn from a pre-sampled fixture of held-out rows rather than
// generated at random. That matters more than it looks: the categorical encoders
// take a different code path for a value present in the training frequency table
// than for one that misses and falls to the UNSEEN bucket. Random payloads would
// exercise the miss path almost exclusively and measure a system nobody runs.

import { SharedArray } from 'k6/data';

// SharedArray loads once per test run and shares one copy across all VUs.
// A plain array would be copied into every VU's memory, which at 200 VUs turns
// a 5 MB fixture into a gigabyte and measures the load generator's GC rather
// than the system under test.
export const rows = new SharedArray('transactions', function () {
  const raw = open('/fixtures/load-fixture.json');
  return JSON.parse(raw);
});

export function randomRow() {
  return rows[Math.floor(Math.random() * rows.length)];
}

/**
 * Build an ingest payload.
 *
 * A fresh transactionId per request by default: reusing ids would exercise the
 * ledger's idempotency path and measure duplicate suppression instead of
 * throughput. The duplicate-injection test sets that ratio deliberately, at the
 * producer, rather than smuggling it into the load profile.
 */
export function payload(iteration, vu) {
  const row = randomRow();
  return JSON.stringify({
    transactionId: `lt-${vu}-${iteration}-${Date.now()}`,
    fields: row.fields,
  });
}

export const jsonHeaders = { headers: { 'Content-Type': 'application/json' } };
