# Proposal

Draft stub from change 013-1 (2026-12-16); the maintainer places it in the order table.

Depends on: 013-1-place-recursive-extends-and-dedup-expansion (corrected recursive statistics).

## Why

After 013-1 the LDBC-shaped recursive queries run on plans shaped like native's and all return, but stay 1.8-2.5x
native, and ic11 got slower. Scope of every number: AWS c7i.4xlarge, C1E/C6 off, Temurin 25.0.4.1, LDBC SNB SF1,
interpreted, 3 interleaved rounds of one fork, native `v0.22.1` same host, smoke `smoke-013-1` (indicative only);
median ms at 1 / 4 workers:

| Query | Native | 013-1 | Head/native |
|---|---|---|---|
| ic03 | 234 / 134 | 593 / 295 | 2.54 / 2.21 |
| ic05 | 3767 / 1103 | 8215 / 2280 | 2.18 / 2.07 |
| ic06 | 2160 / 668 | 4482 / 1532 | 2.08 / 2.29 |
| ic09 | 5134 / 1499 | 9368 / 2688 | 1.82 / 1.79 |
| ic11 | 12.9 / 10.9 | 13.5 / 9.0 | 1.05 / 0.82 |

ic11 is 1.19x (1 worker) and 1.34x (4 workers) slower than the same tree without the 013-1 statistics change (11.3 /
6.7 ms; the noise cell agrees with head): its plan changed with the corrected `knows` estimate.

## What Changes

1. **Attribute first.** Profile ic03/ic05/ic06/ic09 at SF1 (async-profiler, 1 and 4 workers) on the 013-1 plans:
   how much is the expansion, the hash payloads after it, and the long build chains of ic05 (~97 entries per key)
   and ic09 (6.1 per key; see draft 043).
2. **C32, duplicate-insensitive expansion** (moved from 013-1): frontier sets with per-level deduplication when every
   consumer ignores multiplicity (ic05's `count(DISTINCT f)`, ic06; not ic03's `count(*)`). The 005-session evidence
   (SF0.1 smoke, 4-52x native) predates 013-1 and is re-measured against the table above.
3. **C14, parallel and multi-source variable-length search** (moved from 013-1): parallel source batches on workers.
4. **ic11 plan regression:** compare the 013-1 plan with the previous one (join-order trace), find which estimate
   prefers it, and correct the cost rather than pin the old plan.

## Impact

`graph` (recursive runtime), `optimizer` (cost model), `processor`, `benchmark` (cells for the shapes above).
