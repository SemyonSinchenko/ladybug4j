# Proposal

Draft stub from change 043 (2026-12-17); the maintainer places it in the order table.

Depends on: 043-cut-one-row-batch-decode-and-view-costs.

## Why

043 cut the per-view validation of one-row batches (a cached covered row count) and batched the matches of flat
hash probes, but LSQB q4 stays above twice native: its time is spread over the per-bound-node path of chained flat
extends, not over one hot spot. Line-level CPU profile of q4 (043 working tree, AWS c7i.4xlarge host B, C1E/C6 off,
LSQB SF1, interpreted, warm, 1 worker, async-profiler CPU at 100 µs with line numbers, one run, indicative), share
of samples:

- `RelTableScanState` CSR header decode 27 % inclusive (`decodeHeaders`), column segment decode 27.7 % inclusive;
- `nextWindowed` per-window bookkeeping 8.5 %; bit-packed per-value decode of short neighbour runs and header windows
  8.6 %;
- bound-node capture at `init` (one bound node per batch) 8.7 %;
- validated views (`checkedView`) about 3.5 % after 043's covered-row cache.

Each extend receives one bound node per batch from the flat group before it, so every CSR header window, neighbour
run and decoder setup is paid per bound node. Native pays the same shape, so a constant-factor cut of each piece
does not reach 2.0 of native; the cost has to move from per bound node to per batch of bound nodes.

Evidence from 055: 055 attribution (2026-12-20; AWS host A, c7i.4xlarge, C1E/C6 off, 053 tree, interpreted, 1 worker,
warm, one profiled run per query, indicative) on the fanout workload, the same 1,048,576 edges at every degree:
`d0001-count` 73.7 ms against `d1024-count` 3.4 ms, with 1,048,576 one-edge batches through extend, projection and
aggregate at degree 1 against 1,024 batches at degree 1,024; `d0001-two-hop` 1,677 ms against `d1024-two-hop` 430 ms,
the second extend 1,479 against 428 ms over the same 7.3 million edges, one bound node per batch in both.

## What Changes

- Candidate: a chained flat extend reads several bound nodes per batch (a multi-node bound batch with a per-row
  parent index), so header windows, neighbour runs and decoder setup amortize over the batch; the consumer keeps
  native factorization semantics through the parent index.
- Candidate: decode the CSR headers of the bound nodes of one batch in one sorted pass (word at a time, 009's
  decoders) instead of one window per node.
- Gate: LSQB SF1 q4 below 2.0 of native at 1, 4 and 8 workers, 4 rounds with a noise twin; no LSQB or LDBC
  regression-set query worse than the noise band.

## Impact

`storage` (CSR scan state), `processor` (extend, flatten), `planner` (factorization of chained extends).
