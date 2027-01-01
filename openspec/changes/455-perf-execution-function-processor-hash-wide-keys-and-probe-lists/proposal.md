# Proposal: Hash wide keys well and probe constant IN lists

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

- **#1835:** `count(DISTINCT v)` over INT128 values `i * (2^64 + 1)` takes 135 ms at 4,096 rows and
  2,163 ms at 16,384 (16x for 4x). `HashDefinitions.hashInt128(low, high) = murmur(low) ^ murmur(high)`
  is 0 whenever low == high, so all such values share a bucket; `hashInternalId` has the same shape
  when tableId == offset, and INTERVAL likely too.
- **#1626:** IN scans its list for every row: over 300k unwound rows, no IN 12 ms, `IN [1,000
  literals]` 136 ms, `IN range(0, 299999, 3)` (100k elements) 9.6 s, one worker.

## What Changes (candidate)

1. Combine the halves of wide keys asymmetrically (for example `murmur(high ^ murmur(low))`); first
   check that no native-format reader depends on the current function (keep a native-compatible one
   where it does). Probe-length unit test and a bounded-time count(DISTINCT) test.
2. When an IN list is constant for the query, batch or morsel (literal, parameter, WITH-bound),
   build a hash set (or sorted array) once and probe it; a kernel decision record per AGENTS.md.

## Scope

function/kernel `HashDefinitions`, hash tables, LIST_CONTAINS/IN kernels and codegen. #1626 needs a focused JMH case.
