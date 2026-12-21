# Proposal

Draft stub from change 054 (2026-12-20); the maintainer places it in the order table.

Depends on: 054-form-fused-stages-across-operators (candidates C24, C25, C41 and the open parts of C45, without
a bound there).

## Why

054's attribution (AWS r7i host R, eager and interpreted, 1 worker, scenario-medium, LDBC SF1 and LSQB SF1, one
session) found no bound for these candidates in the current suites:

- partial fusion around an unsupported node: 2 of 76 queries fall back (`str-lower-utf8`, `str-regex`, both
  node-scan predicates with a string output or a regex), and both spend their time in the scan's decode;
- string outputs and structural kernels (C24, C25): no hot region produces a string, list or struct;
- common subexpressions across a filter and a projection: no query repeats a call across them;
- one scan-decode-filter-aggregate stage (C41): node-scan queries spend 97-100 % in the scan, the aggregate
  boundary under 1 %;
- stage membership by cost: no region mixes cheap and expensive nodes on a hot path.

The ideas stay open because the suites do not exercise them, not because a fair prototype lost.

## What Changes

- First, scenario queries that exercise each shape (string-producing projections over many rows, list and struct
  outputs, a repeated call in a filter and a projection, an unsupported node beside a fusable one), added with
  036-extend-scenario-workloads or here.
- Then an upper bound per shape (hand-written fused loop against the current stages) and an implementation only
  where the bound pays, with a kernel decision record for any multi-flavour kernel.

## Impact

`codegen` partition, stage IR and emitter; `benchmark` scenario workload.
