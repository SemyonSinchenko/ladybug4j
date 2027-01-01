# Proposal: Split fused aggregate arguments to the method size

Status: draft stub, from 411-2 (2027-01-01).

## Why

411-2 splits a stage class to 5,000 bytes per method by halving the aggregates per update group method and
then the nodes per run. One fused aggregate argument is evaluated per row inside the update's `reduce<a>` or
`group<g>` method, so neither step shrinks it: a fused `sum` of 16 terms
`(CAST(n.<column> AS INT64) % (7 + i))` over types-small keeps a 5,524-byte `reduce0`, where 411-13 measured
the settled time per term jump from about 1.3 ms to 18-35 ms (AWS c7i, JDK 25, 1 worker), and at 32 or more
terms the whole region falls back with `BYTECODE_BUDGET` (411-2's `FusedArgumentQueriesTest` case has 48).

## What Changes (candidates, to measure)

- **Materialize the argument:** when an aggregate's method exceeds the split size at one aggregate per group,
  drop that aggregate from the fused arguments (its root becomes -1): the region writes the argument through
  its runs, which the node cap splits, and the update reads the vector. The adaptive path builds its
  `FusedAggregateUpdate` from the analysis's fused arguments, so the analysis, not the compiler, must decide,
  from a size estimate of the closure, or the compiler's decision must reach both paths.
- **Split the closure:** evaluate the lower part of the argument's closure in a run into scratch vectors and
  the rest in the update.

## Audit first

Reach: fused arguments over 5,000 bytes in the suites (none in 411-2's corpora: the largest generated method
was 3,360 bytes). If none, the item is a robustness fix against the interpreter fallback, justified by a test
and the 411-13 ladder, not by the suites.

411-2's gate (AWS c7i host C, 1 worker, warm, types-small): the fused `sum-k014` runs 36.5 ms generated against
46.7 ms interpreted, `sum-k016` (5,524-byte `reduce0`) 73.1 ms against 52.4 ms. A materialized argument would
go through the runs that 411-2 splits, whose filter ladder ties the interpreter at 16-20 terms and loses from
24; so the candidate is measured against the interpreter, not only against the unsplit form.
