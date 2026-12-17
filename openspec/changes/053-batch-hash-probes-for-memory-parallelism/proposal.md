# Proposal

Draft stub from change 013-4 (2026-12-17); the maintainer places it in the order table.

Depends on: 013-4-form-stages-and-probe-shapes (candidate C47, bounded there).

## Why

A hash-join probe looks keys up one after another, so cache misses do not overlap. Evidence (013-4; AWS
c7i.4xlarge host A, C1E/C6 off, async-profiler CPU at 1 worker after warm-up, LSQB SF1, bench jar after 013-3,
one session, indicative only): the chain walk `HashTable.first` and its loads take about 10 % of LSQB q8's
samples, which bounds what interleaved lookups can save there; the 005 session found 25-35 % in the flat-key
probe of q2, q5 and q8 (all probe work, not only misses). Java has no prefetch instruction, but independent loads
let the CPU overlap misses.

## What Changes

1. A probe that hashes a whole batch first and then resolves the bucket heads and the first chain entries of the
   batch in separate passes (group prefetching by independent loads), behind the same probe contract, with a
   kernel decision record against the current probe.
2. LSQB q2, q5, q8 and the LDBC join-heavy queries at 1 and 8 workers (HEAD-vs-HEAD noise cell, four forks).
