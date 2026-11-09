# Spec Delta

## MODIFIED Requirements

### Requirement: Supported hash join shape
The physical mapper SHALL map a logical hash join of any join type (`INNER`, `LEFT`, `MARK`, `COUNT`) whose keys are all node internal IDs to a build sink and a probe operator. A hash join with a key that is not a node internal ID SHALL fail at mapping with the stable hash-join unsupported-feature diagnostic before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Neighbour-property join maps
- **WHEN** a plan whose hash join is keyed on `nbr._ID` with a node-table scan of `nbr` as its build side is mapped
- **THEN** the build side ends in a hash-join build sink, and the probe operator sits in the pipeline that consumes the probe side

#### Scenario: Multi-key join maps
- **WHEN** a plan whose hash join has two node internal-ID keys is mapped
- **THEN** mapping succeeds with both keys on the build sink and the probe operator

#### Scenario: Left join maps
- **WHEN** a plan whose left hash join is keyed on `a._ID` with flat probe keys is mapped
- **THEN** mapping succeeds with a build sink and a left probe operator

#### Scenario: Mark and count joins map
- **WHEN** plans whose mark join and count join are keyed on node internal IDs are mapped
- **THEN** mapping succeeds with a build sink and a mark or count probe operator

#### Scenario: Non-inner join rejected
- **WHEN** a plan containing a mark or count hash join keyed on a property value is mapped
- **THEN** mapping fails with the stable hash-join diagnostic naming the key, not the join type

#### Scenario: Non-ID key rejected
- **WHEN** a plan containing a hash join on a property value key, including a left join of an optional leg or a mark or count join of a subquery correlated through a property, is mapped
- **THEN** mapping fails with the stable hash-join diagnostic naming the key, and the memory governor and snapshot registry are unchanged

## ADDED Requirements

### Requirement: Mark join result semantics
A `MARK` hash join SHALL return every probe tuple exactly once, with its probe columns, selection and multiplicity kept, and a non-null `BOOL` mark: true when some build tuple's keys all equal the probe tuple's keys, otherwise false, as native `getMarkJoinResult` writes it. A probe tuple with a null key, and every probe tuple over an empty build side, SHALL get false. The build side SHALL add no payload column.

#### Scenario: Matched and unmatched probe tuples
- **WHEN** a mark join's probe side holds a tuple whose key appears three times on the build side and one whose key does not appear
- **THEN** the output holds each probe tuple once, the first with mark true and the second with mark false

#### Scenario: Empty build side of a mark join
- **WHEN** a mark join's build side is empty
- **THEN** every probe tuple is returned once with mark false

#### Scenario: Null probe key on a mark join
- **WHEN** a probe tuple's key is null because an optional match null-extended it
- **THEN** it is returned once with mark false, for flat and unflat probe keys

#### Scenario: Partial key match on a mark join
- **WHEN** a two-key mark join's build tuple equals a probe tuple on the first key only
- **THEN** that probe tuple's mark is false unless another build tuple matches both keys

### Requirement: Mark probe keys
A mark join with one internal-ID key over a unique build key SHALL probe an unflat key group in place, writing one mark per selected position, without compacting the selection. Every other mark join SHALL have flat probe keys and write one mark per probe tuple. Mapping a mark join whose probe keys are unflat where native requires them flat SHALL fail as a planner invariant violation.

#### Scenario: Unflat mark probe
- **WHEN** a mark join over a unique build key probes an unflat group of 2,048 keys under an indexed selection
- **THEN** the selection is unchanged, and every selected position's mark is true exactly when its key is on the build side

#### Scenario: Mark probe tiers agree
- **WHEN** the same mark join runs with flat and unflat probe keys, with 1 and 3 workers and with every join table variant
- **THEN** every mark equals the reference interpreter's

### Requirement: Count join result semantics
A `COUNT` hash join SHALL return every flat probe tuple exactly once, with its probe columns, selection and multiplicity kept, and a non-null `INT64` count: the count its one matching aggregated build tuple carries, otherwise `0`, as native `getCountJoinResult` writes it. A null probe key, and an empty build side, SHALL give `0`. Its probe keys SHALL be flat, and mapping one with unflat probe keys SHALL fail as a planner invariant violation.

#### Scenario: Counted and uncounted probe tuples
- **WHEN** a count join's build aggregate holds count 3 for one key, and a probe tuple has that key while another has a key the build side lacks
- **THEN** the output holds the first with count 3 and the second with count 0

#### Scenario: Empty build side of a count join
- **WHEN** a count join's build side is empty
- **THEN** every probe tuple is returned once with count 0

#### Scenario: Null probe key on a count join
- **WHEN** a count join's probe key is null
- **THEN** the probe tuple is returned once with count 0

### Requirement: Steady-state mark and count probe allocation
The mark and count probes SHALL allocate no Java object per probe tuple or per batch in steady state, measured per thread with the JDK `ThreadMXBean`, on the matched and unmatched paths, and for flat and unflat mark probes.

#### Scenario: Mark and count probe allocation budget
- **WHEN** a mark join and a count join each probe many steady-state batches that mix matches and misses
- **THEN** the per-thread allocated bytes stay within the probe allocation budget the inner join meets
