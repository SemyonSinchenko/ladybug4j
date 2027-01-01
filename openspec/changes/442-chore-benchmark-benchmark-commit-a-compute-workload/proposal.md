# Proposal: Commit a compute workload for code-generation gates

Status: draft (2026-12-29), from the 411-32 gate plan. Codegen block, first (placed first on 2027-01-01
in the consolidation of the codegen drafts): every later codegen change gates on it. Since then two
more gates ran from uncommitted query files and belong here: 411-2's filter ladder (a filter over one
sum of k fallible terms on types-small, k = 8-48, and the fused `sum` of k terms) and 411-13's
LDBC-shaped compute set (`b1-bool-knows`, `b3-bool-work` and their relatives).

## Why

LDBC and LSQB are join suites: on the 411-30/31 gate (AWS c7i, LDBC SF1, 1 worker, four rounds)
eager over interpreted was 1.005 and adaptive over interpreted 1.012, so they cannot tell a good path
choice from a bad one. The maintainer expects code generation to pay on temporal queries, boolean
expressions, arithmetic and other CPU-bound expressions, highly selective filters inside extends, and
fan-out (maintainer decision of 2026-12-29). The gate kit has temporal, fan-out and types workloads,
but no CPU-bound expression workload over a graph schema.

The 411-32 gate runs 12 queries adapted from the maintainer's benchmark suites (custom boolean, math,
datetime, strings and sparse) to the gate's LDBC SF1 schema, from an uncommitted file. A laptop smoke
run (6 runs per query, not a measurement) already splits them: eager is faster than interpreted on the
arithmetic and date-part queries (m1 12.6 against 22.1 ms, ts1 286 against 344 ms) and slower on the
boolean ones (b1 202 against 157 ms, b3 99 against 72 ms).

## What changes

- A committed `compute` workload under `benchmark/harness/workload/` on the LDBC SF1 dataset: the
  boolean, arithmetic, transcendental, date-part, regular-expression, sparse-window and selective-extend
  queries, with literal parameters, checksums and provenance as the other workloads have.
- The workload is part of every code-generation gate's decision suites; LDBC and LSQB stay as
  regression suites.

## Open questions

- Whether decimal and string-function queries on the temporal dataset belong here or in the temporal
  workload.
- Whether a 1-worker and an 8-worker cell are both needed for every query.
