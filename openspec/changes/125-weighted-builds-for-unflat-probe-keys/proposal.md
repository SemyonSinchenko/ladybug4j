# Proposal

Draft stub from change 108 (2026-12-24); the maintainer places it in the order table.

## Why

Change 108 weighs only flat-key, non-intersection, non-unique-key hash-join builds (design D4). A build over a
weighted walk whose probe key is unflat still stores each tuple once per walk, because an unflat probe emits the
matches of many entries in one factorized group with one batch multiplicity. In the LDBC-shaped SF1 plans checked on
2026-12-24 (ic03, ic05, ic06, ic09, ic12, bi04) no such build occurs: the walk-fed builds of ic03 and ic06 are on
the probe side or unique-key builds. No list-payload weighted build is planned by any query test either (the
combination is implemented but covered only by reasoning, design risk 1 of 108).

## What Changes

- Only if a measured plan needs it: an unflat-key weighted probe that splits its output into runs of equal weight
  (or repeats matches), with a query test that plans a weighted build with list payload groups.
- Gate: the plan that motivates it, weighted vs copies, 1 and 4 workers, noise cell, four forks.

## Impact

`processor` (unflat-key probe), `optimizer`/`PhysicalMapper` (flag condition).
