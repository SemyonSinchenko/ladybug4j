# Proposal: Checksum list columns in the benchmark runner

Status: draft stub, from change 486 (2027-01-02); not implemented; unplaced.

## Why

`benchmark/.../ResultChecksum` folds fixed-width, string and internal-ID columns only; any other
Arrow vector (a `ListVector`, a struct other than an internal ID, a map) fails the query with
"column '...' has an unexpected Arrow type". The benchmark project's SNB ic1 (`universities`,
`companies` as lists) and ic14 (`personIdsInPath`) therefore fail in the matrix runner, and 486
had to wrap those columns in `size()`, which measures a different query.

## What Changes (candidate)

- Fold nested vectors recursively: a list as its length and its elements' words in order, a struct
  as its fields' words in order, nulls at every level as the null word; the ordered and unordered
  checksums keep their row semantics.
- A unit test per nested shape with hand-checked equal and unequal results, and the native side of
  the comparison (native results through the same Arrow export) checked alike.

## Impact

`benchmark` (`ResultChecksum`, `BenchmarkWorkerTest`).
