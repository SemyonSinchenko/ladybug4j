## MODIFIED Requirements

### Requirement: Factorization preserved across streaming operators
Streaming operators SHALL preserve selections, multiplicity, factorization domains, and packed child slices of their input. Flatten SHALL expose one selected row of its group per output without copying vector data. Only the result collector and accumulate SHALL materialize rows. The root result collector and the collectors of a union's arms SHALL be the only operators that expand a cross product of groups into rows, and each SHALL count every expanded row. An accumulate SHALL store factorized tuples without expanding them and SHALL count no flattened row.

#### Scenario: Unflat neighbours stay factorized
- **WHEN** an extend output passes through a filter on the bound node's flat columns
- **THEN** the neighbour group stays unflat with its packed slices, and no vector data is copied

#### Scenario: Multiplicity in results
- **WHEN** a result collector receives a batch with multiplicity greater than one
- **THEN** the result contains each tuple that many times, and the expansion is counted

#### Scenario: Accumulate counts no flattened rows
- **WHEN** a plan whose accumulate holds payloads of a flat group and an unflat group is executed with profiling
- **THEN** the accumulate's profile counts its output rows and zero flattened rows

## REMOVED Requirements

### Requirement: Deferred physical operators fail at mapping
**Reason**: Change 154 implements the cross product; the remaining deferred operators move to "Deferred physical operators keep their contracts", without the cross-product scenario.
**Migration**: None.

### Requirement: Uncorrelated parts keep the cross-product placeholder
**Reason**: Change 154 implements the cross product; uncorrelated parts and optional legs run, as "Cross product results" specifies.
**Migration**: None.

### Requirement: Subquery exclusions fail before side effects
**Reason**: An uncorrelated subquery now runs through the cross product; the property-correlated exclusion moves to "Property-correlated subqueries fail before side effects".
**Migration**: None.

## ADDED Requirements

### Requirement: Deferred physical operators keep their contracts
Hash join on non-ID keys or with a `MARK` or `COUNT` join type, rel-table count, and secondary-index scan SHALL each have a located physical contract. Until their implementing stage, mapping a plan that contains one SHALL fail with that contract's stable unsupported-feature diagnostic. The failure SHALL happen before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Hash join plan rejected
- **WHEN** a plan containing a hash join on a non-ID key is mapped
- **THEN** mapping fails with the stable hash-join diagnostic, and the memory governor and snapshot registry are unchanged

#### Scenario: Unknown planned access mode
- **WHEN** a primary-key scan is planned with an index access mode that the opened storage cannot provide
- **THEN** mapping fails with a stable diagnostic naming the table, the index, and the requested mode

### Requirement: Property-correlated subqueries fail before side effects
A subquery correlated through a property SHALL fail at mapping with the hash-join diagnostic before a snapshot is acquired, a buffer is allocated, or a task is scheduled.

#### Scenario: Property-correlated subquery
- **WHEN** `MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN a.ID` runs through `Connection`
- **THEN** it fails with `LBJ-processor-hash-join`, and memory and snapshot counters are at baseline

### Requirement: Cross product results
A cross product SHALL return every combination of a probe tuple and a build tuple, as native `CrossProduct` does: its build side is collected once into the execution's tables, as factorized tuples when its columns lie in several groups, and read back whole for every probe batch by each worker. A regular cross product over an empty build SHALL return no row; an optional one SHALL return each probe tuple once with its build columns null. An uncorrelated later part, an uncorrelated optional leg, an uncorrelated subquery and a disconnected pattern SHALL run through it.

#### Scenario: Disconnected pattern
- **WHEN** `MATCH (a:P), (o:O) RETURN a.id, o.id` and a filtered variant with an extension run with 1 and 3 workers
- **THEN** every pair is returned once, and an empty side returns no row

#### Scenario: Uncorrelated optional leg
- **WHEN** `MATCH (a:P) OPTIONAL MATCH (b:O) WHERE b.id = 1 RETURN a.id, b.id` runs, and the same query whose filter matches no `O`
- **THEN** every `a` is returned with `1`, and with null in the second

#### Scenario: Match after a keyless aggregate
- **WHEN** `MATCH (a:P) WITH COUNT(*) AS n MATCH (b:P) RETURN b.id, n` runs
- **THEN** every `b` is returned with the count of `a`

#### Scenario: Uncorrelated subquery
- **WHEN** `MATCH (a:P) WHERE EXISTS { MATCH (b:P) WHERE b.id = 3 } RETURN a.id` runs, and the same query whose subquery matches nothing
- **THEN** every `a` is returned, and no row

### Requirement: UNION results
A union SHALL return every row of each single query in order, as native `UnionAllScan` does: each arm's rows are collected, its groups expanded, and a scan reads every arm's table; `UNION` SHALL return each distinct row once through a distinct over the columns. An arm SHALL supply each column at its position, whatever it repeats, and an internal ID column is nullable when it is in any arm.

#### Scenario: Union and union all
- **WHEN** `MATCH (a:P) RETURN a.g UNION ALL MATCH (b:P) RETURN b.g` and its `UNION` form run with 1 and 3 workers
- **THEN** the first returns every row of both arms and the second each group once

#### Scenario: Arms of different shapes
- **WHEN** a union of an extension, a scan returning one column twice, an empty arm, and an arm with its own order and limit runs
- **THEN** it returns every row of every arm
