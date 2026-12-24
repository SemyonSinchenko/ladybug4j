# Proposal

Draft stub from change 102 (2026-12-24); the maintainer places it in the order table.

Depends on: 102 (static source splits), decision 124.14 (no work-stealing pool).

## Why

Change 102 removes the source-side skew it attributed (bi04 pipelines 0 and 1, LSQB q3 pipeline 9): at 8 workers on LDBC/LSQB SF1 the largest morsel's share of the sink rows fell from 38%, 19% and 65% to 12%, 11% and 13% (laptop JFR morsel counts, deterministic, one run per cell; design D1 of 102). It does not cover fan-out that arises after the first extend: a second hop whose bound rows come from an extend, a probe whose matches concentrate on a few build keys, or a non-resident (spilled) tuple table. Change 102 did not prototype the hand-off, so the idea is open, not rejected.

## What Changes

- Attribute, on AWS after the 102 gate, which pipelines of LDBC and LSQB SF1 still have a largest morsel over twice the mean at 8 workers, and where the fan-out arises.
- If any remain: hand fanned-out output batches from a busy worker to idle workers of the same pipeline through the scheduler, with leases retained before publication, against decision 124.14; or extend list replicas to a second hop.

Gate: the residual pipelines at 4 and 8 workers, against the 102 tree with a noise cell and four forks; LSQB and LDBC regression sets unchanged.

## Impact

`processor` (scheduler, pipeline tasks, sinks).
