# Proposal: Join and compare collected nodes by ID

Status: draft stub from change 418 (2026-12-28); scope to be designed.

## Why

Change 418 carries ic5's collected `otherPersons` list as a payload of the correlated optional
match's deduplication, keyed by `forum._ID` alone. The rest of ic5's cost stays:

- The correlated `LEFT` join still keys on `[otherPersons, forum._ID]`, hashing and comparing the
  list of whole node values per outer row, although `forum._ID` determines the list on both sides.
- `collect(otherPerson)` collects whole node structs (22 MB over 9,886 forums), and
  `otherPerson2 IN otherPersons` compares node structs without compilation (about 1.3 s of CPU).

## What Changes

- Drop a join key that the other keys determine on both sides (the dependency rule of change 418
  applied to correlated join conditions), keeping the value as a build payload.
- Collect only node internal IDs when nothing but ID comparisons (`IN`, `=`) reads the list, and
  compare nodes by ID.
- Measure ic5 and every query whose plan changes.

## Evidence from the benchmark run of 2027-01-02 (ladybug4j 53a9826)

SNB SF1 (`aws-all10-main`, m7a.4xlarge, 16 CPUs, warm): ic5 takes 37,240 ms against duckpgq's
45.9 (811x) and native's 682. A laptop profile at SF0.1 shows one pipeline at 1.26 s with CPU about
equal to wall (one worker or heavy skew) and 1.8 GB of operator memory, and the list collect running
single-worker for 264 ms. ic5 is the largest ratio of the whole run.

## Capabilities

### Modified Capabilities
- `optimizer/rules`, `processor/hash-join`

## Impact

`optimizer`, `processor` (join keys, list membership).
