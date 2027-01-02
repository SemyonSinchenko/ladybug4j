## MODIFIED Requirements

### Requirement: Supported hash join shape
The physical mapper SHALL map a logical hash join of any join type (`INNER`, `LEFT`, `MARK`, `COUNT`) whose keys are all node internal IDs to a build sink and a probe operator. It SHALL also map a `LEFT`, `MARK` or `COUNT` join whose value conditions (from optional legs and subqueries correlated through a value), an `INNER` join whose value conditions replace a cross product, and the `INNER` join of a seeded chain on its correlated node IDs and its key, each have one key type on both sides, scalar or, when every probe key is flat, nested (a correlated collected list), next to any node-ID keys: the build stores and the probe compares value keys through the shared hash table's key shapes under join equality, one probe tuple at a time, and only a build whose keys are all node internal IDs gets a generated key hash stage, the direct-address variant, run heads, a weight or an intersect. A hash join whose value condition has a nested key with an unflat probe key, probe and build keys of different types, a node, relationship or recursive relationship value, or a correlated INTERVAL key (the same expression on both sides) SHALL fail at mapping with the stable hash-join unsupported-feature diagnostic naming the key, whatever the join type, before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: ID-keyed joins map
- **WHEN** plans whose inner join is keyed on `nbr._ID` with a node-table scan of `nbr` as build side, whose join has two internal-ID keys, and whose left (flat probe keys), mark and count joins are keyed on internal IDs are mapped
- **THEN** each maps with the build side ending in a hash-join build sink holding every key, and an inner, left, mark or count probe operator in the pipeline that consumes the probe side

#### Scenario: Value-keyed joins run
- **WHEN** `MATCH (a:P) WHERE a.id < 8 OPTIONAL MATCH (b:P) WHERE b.grp = a.grp AND b.id < 8 RETURN a.id, b.id`, the same leg with `b.grp > a.grp`, an optional leg on a STRING key with and without a matching build value, and EXISTS, NOT EXISTS and COUNT subqueries correlated through `b.grp = a.grp` and `b.id < 12` run with 1 and 3 workers in every execution mode
- **THEN** each returns the rows a plain-Java reference computes, null-extended, `false` or `0` where no build tuple matches

#### Scenario: Seeded-chain join runs
- **WHEN** a seeded chain joins back on a node ID and an INT64 key with 1 and 4 workers in every execution mode
- **THEN** each probe tuple matches exactly the build tuples equal on both keys

#### Scenario: Unsupported value key rejected
- **WHEN** a value-keyed mark or count join is mapped with its build key retyped to STRING against an INT64 probe key, or with one INTERVAL expression as both keys
- **THEN** mapping fails with `LBJ-processor-hash-join` naming the key, and the memory governor and snapshot registry are unchanged

#### Scenario: Value-keyed probe allocation
- **WHEN** a warmed value-keyed LEFT and MARK join on an INT64 and on a STRING key runs over 2,000 and 10,000 probe tuples with one worker
- **THEN** the worker heap grows by at most the shared allocation helper's tolerance per extra probe tuple
