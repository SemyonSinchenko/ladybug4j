# Proposal

Draft stub from change 069 (2026-12-22); the maintainer places it in the order table.

Depends on: 069-batch-bound-nodes-through-chained-flat-extends.

## Why

069 shared the decoded segments of CSR groups, which cut the per-switch cost of a one-node bound batch
(`fanout` d0001-two-hop 0.69 of the tree before it on the laptop; see 069 design D1-D2 and its gate results). On AWS
(069 gate, 4 rounds) `fanout` d0001/d0016-two-hop ran at 0.73-0.76 of the tree before at 1 and 4 workers, but LSQB
SF1 q4 stayed at 2.59 of native at 1 worker and 2.46 at 8, so q4's cost is not the per-switch setup 069 removed. Two
levers stayed open:

- A multi-node bound batch with a per-row parent index (069's proposal, first candidate): a chained flat extend
  would read the neighbours of several bound nodes per batch, so header windows, neighbour runs and decoder
  setup amortize over the batch. It changes the factorization every consumer of the extend's bound group sees.
- The first CSR header window after a jump: `NODE_WINDOW_MIN` 16 to 2 cut d0001-two-hop from about 820 to 734 ms
  on the laptop after 069 (interpreted, 1 worker, 2 rounds, indicative), but 16 is binding decision 124.12,
  measured on ascending degree-1 buckets; strided ascending walks would lose window hits with a smaller window.

## What Changes

- Re-attribute LSQB q4 and `fanout` d0001-two-hop after 069 on AWS. Measure the window lever first (it is a
  constant), on `fanout` ascending and random bound orders and LSQB/LDBC, against 124.12's workload.
- Prototype the multi-node bound batch only if the attribution still shows per-bound-node setup as the largest
  share; design its parent index against `PackedChildSlices` and the flat-probe batching of 043.
- Gate: LSQB SF1 q4 below 2.0 of native at 1, 4 and 8 workers, 4 rounds with a noise twin; no LSQB or LDBC
  regression-set query worse than the noise band.

## Impact

`storage` (CSR scan state), `processor` (extend, flatten), `planner` (factorization of chained extends).
