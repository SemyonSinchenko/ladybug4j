# Proposal: Collect flat tuples in batches

Status: draft stub from change 424 (2027-01-02); scope to be designed.

## Why

After change 424, ic5 (laptop SF0.1) no longer scans or carries `Person` properties, yet stays near
1 s warm. Its profile shows the `collect(otherPerson)` part working on a flat group: each of 51,204
(forum, member) tuples is its own batch, so the projection packing the node value (522 ms in the
profiled run), the hash aggregate collecting it (535 ms), the probe on `forum._ID` feeding the
optional leg (370 ms) and `LIST_CONTAINS` over the collected list (176 ms) pay per-batch costs per
tuple. The optional leg's join also still keys on `[otherPersons, forum._ID]` although
`forum._ID` determines the list on both sides (27 ms, 3 %; item 1 of draft 424).

## What Changes

- Find why the membership extension leaves its output flat before the projection and aggregate,
  and let them consume the unflat group (or batch flat tuples) where the aggregate allows it.
- Drop a join key the other keys determine on both sides, keeping its value as a build payload,
  if the profile after the first item still shows it.
- Measure ic5 against native in one AWS session.

## Capabilities

### Modified Capabilities
- `planner/logical-query`, `processor/hash-aggregate`

## Impact

`planner` (flattening), `processor` (aggregate and projection over flat tuples).
