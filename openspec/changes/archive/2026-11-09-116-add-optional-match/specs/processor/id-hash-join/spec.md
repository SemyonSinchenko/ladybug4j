# Spec Delta

## ADDED Requirements

### Requirement: Left join result semantics
A `LEFT` hash join SHALL return, for every probe tuple, one output tuple per build tuple whose keys all equal the probe tuple's keys. A probe tuple with no such build tuple SHALL produce exactly one output tuple, whose build payload columns are all null, as native `getLeftJoinResult` does. The probe columns, selection and multiplicity of every probe tuple SHALL be kept.

#### Scenario: Unmatched probe tuple is null-extended
- **WHEN** a probe tuple's key does not appear on the build side of a left join
- **THEN** it produces one output tuple carrying its probe columns and a null in every build payload column

#### Scenario: Matched probe tuple
- **WHEN** a probe tuple of a left join matches three build tuples
- **THEN** it produces three output tuples, one per build tuple, and no null-extended tuple

#### Scenario: Multiplicity kept
- **WHEN** an unmatched probe tuple carries multiplicity 3
- **THEN** its one null-extended output tuple carries multiplicity 3

#### Scenario: Partial key match
- **WHEN** a two-key left join's build tuple equals a probe tuple on the first key only
- **THEN** that probe tuple is null-extended unless another build tuple matches both keys

### Requirement: Left probe keys are flat
A left join's probe keys SHALL be flat, as native `requireFlatProbeKeys` requires for every `LEFT` join. Its probe SHALL emit the matches of one flat probe tuple across consecutive batches, each exactly once, or the one null-extended tuple. Mapping a left join whose probe key is unflat SHALL fail as a planner invariant violation, never with a user diagnostic.

#### Scenario: Many matches across batches
- **WHEN** a flat probe tuple of a left join matches more build tuples than one output batch holds
- **THEN** its matches are emitted across consecutive batches, each exactly once, and no null-extended tuple follows them

#### Scenario: Alternating matches and misses
- **WHEN** consecutive flat probe tuples alternate between matching and not matching, with 1 and 3 workers and with every join table variant
- **THEN** the output holds each match once and one null-extended tuple per miss

### Requirement: Null-extended payload values
A null-extended tuple SHALL carry a null of the payload's own type in every build payload column: fixed width, Boolean, UTF-8, internal ID, list, struct, and node and relationship values. A node or relationship value SHALL be null as a whole, as native's pattern evaluator makes it when its internal ID is null. Internal-ID payload columns of a left join SHALL have a validity bitmap. Unused validity tail bits SHALL be zeroed.

#### Scenario: Null of every payload form
- **WHEN** a left join's build side carries one payload column of each value form, and a probe tuple matches nothing
- **THEN** every payload column of its output tuple is null, and the node value column is null as a whole rather than a struct of null fields

#### Scenario: Matched payloads unchanged
- **WHEN** the same build side is probed by matching tuples
- **THEN** every output payload value and null equals the build row it matched, as for an inner join

## MODIFIED Requirements

### Requirement: Supported hash join shape
The physical mapper SHALL map a logical hash join with `INNER` or `LEFT` join type whose keys are all node internal IDs to a build sink and a probe operator. A hash join with a `MARK` or `COUNT` join type, or with a key that is not a node internal ID, SHALL fail at mapping with the stable hash-join unsupported-feature diagnostic before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Neighbour-property join maps
- **WHEN** a plan whose hash join is keyed on `nbr._ID` with a node-table scan of `nbr` as its build side is mapped
- **THEN** the build side ends in a hash-join build sink, and the probe operator sits in the pipeline that consumes the probe side

#### Scenario: Multi-key join maps
- **WHEN** a plan whose hash join has two node internal-ID keys is mapped
- **THEN** mapping succeeds with both keys on the build sink and the probe operator

#### Scenario: Left join maps
- **WHEN** a plan whose left hash join is keyed on `a._ID` with flat probe keys is mapped
- **THEN** mapping succeeds with a build sink and a left probe operator

#### Scenario: Non-ID key rejected
- **WHEN** a plan containing a hash join on a property value key, including a left join of an optional leg correlated through a property, is mapped
- **THEN** mapping fails with the stable hash-join diagnostic naming the key, and the memory governor and snapshot registry are unchanged

#### Scenario: Non-inner join rejected
- **WHEN** a plan containing a mark or count hash join is mapped
- **THEN** mapping fails with the stable hash-join diagnostic naming the join type

### Requirement: Empty join inputs
An empty build side SHALL make an inner join produce no output without failing, and SHALL make a left join null-extend every probe tuple. An empty probe side SHALL produce no output after the build completes.

#### Scenario: Empty build side
- **WHEN** an inner hash join's build side produces no tuples
- **THEN** the query succeeds with an empty result, and the probe side's work is reported in the profile

#### Scenario: Empty build side of a left join
- **WHEN** a left hash join's build side produces no tuples
- **THEN** every probe tuple produces one null-extended tuple

#### Scenario: Empty probe side
- **WHEN** a hash join's probe side produces no tuples
- **THEN** the query succeeds with an empty result, and the build state is released

### Requirement: Null keys never match
A tuple whose join key is null SHALL be discarded on the build side and SHALL match nothing on the probe side, as in native. On a left join, a probe tuple with a null key SHALL produce one null-extended tuple.

#### Scenario: Null probe key
- **WHEN** a probe tuple of an inner join has a null key and the build side is non-empty
- **THEN** it produces no output

#### Scenario: Null probe key on a left join
- **WHEN** a probe tuple of a left join has a null key, with an empty and with a non-empty build side
- **THEN** it produces one null-extended tuple

#### Scenario: Null build key
- **WHEN** a build tuple has a null key
- **THEN** it is not stored, is not counted as a build row, and matches no probe tuple

### Requirement: Join built on the shared hash table
The hash-join build and probe SHALL store and look up build tuples through the shared hash table, with nulls skipped. Build and probe key hashes SHALL come from the one native key hash. The probe SHALL see an explicit no-match outcome per probe tuple. The left probe SHALL be built on that outcome without changing the table, so mark and count probes can be added the same way.

#### Scenario: Build and probe hash alike
- **WHEN** every arrangement of flat and unflat build and probe keys, with one and with two keys, is built and probed
- **THEN** every build tuple is found by a probe tuple with equal keys, and the hashes equal the shared key hash

#### Scenario: Join over every partition count
- **WHEN** the same join runs with one partition and with the default partition count, with one and with several workers
- **THEN** the result multisets are equal

#### Scenario: Left join over every table variant
- **WHEN** the same left join runs against the direct-address and the chained table variant, with one partition and with the default partition count
- **THEN** the result multisets are equal, null-extended tuples included

### Requirement: Steady-state probe allocation
In steady state, the probe, including the left probe on matched and null-extended tuples, and the semi-mask producers and consumers SHALL allocate no Java object per row and no native buffer or heap array per batch.

#### Scenario: Probe allocation budget
- **WHEN** a probe processes many same-shape batches against each join table variant
- **THEN** per-thread allocated heap bytes per batch stay within the documented shell constant, and the governor records no allocation after warm-up

#### Scenario: Left probe allocation budget
- **WHEN** a left probe processes many same-shape batches in which half the probe tuples match and half are null-extended
- **THEN** the same budget holds
