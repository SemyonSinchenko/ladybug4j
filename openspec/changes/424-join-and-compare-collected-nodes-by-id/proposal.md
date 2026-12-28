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

## Capabilities

### Modified Capabilities
- `optimizer/rules`, `processor/hash-join`

## Impact

`optimizer`, `processor` (join keys, list membership).
