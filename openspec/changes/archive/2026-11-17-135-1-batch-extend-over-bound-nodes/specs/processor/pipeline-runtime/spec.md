# Spec Delta

## ADDED Requirements

### Requirement: Extend flattens its bound group in place
A logical `Flatten` of an extend's bound group directly below the extend SHALL be fused into the extend's `ScanRelTable` (native counterpart: native's in-place flatten in `ScanRelTable`; the logical plan keeps the `Flatten`). The extend SHALL expose one bound position at a time as a flat single position without copying, restore the bound selection in its original form before pulling again, and count the exposed rows as its `FLATTENED_ROWS`.

#### Scenario: Physical plan shape
- **WHEN** `MATCH (a:N)-[e:R]->(b:N) RETURN a.id, e.w, b.id` is mapped
- **THEN** the physical plan has no `FLATTEN` operator directly below the `SCAN_REL_TABLE`, whose description says `flatBound`

#### Scenario: Results unchanged
- **WHEN** the LDBC benchmark fragments run with the fused extend
- **THEN** every fragment equals the reference interpreter

#### Scenario: Null bound node
- **WHEN** an optional match null-extends a bound node
- **THEN** the fused extend yields no neighbours for it and the optional row is kept

### Requirement: Extend serves bound nodes as ranges of one decoded batch
A single-table, single-direction extend that flattens its bound group in place SHALL capture the whole bound batch once, decode the rows of many bound nodes per storage batch, and publish each served bound node as its flat position plus the range `ALL(start, count)` of its children in that batch, with no per-node reset, decode, copy or compaction.

#### Scenario: Serving order
- **WHEN** an unsorted bound batch with a duplicated node and a list longer than one batch is extended
- **THEN** nodes are served in node-offset order, the duplicate once per occurrence, and the long list once per batch in adjacency order

#### Scenario: Seeded graph equals the row-by-row reference
- **WHEN** a seeded graph with empty lists, hubs of 2,047, 2,048, 2,049 and 5,000 children, and nullable edge properties is queried for one hop, a filtered hop, a backward hop, two hops, grouped neighbours, an optional match and a limit
- **THEN** every result equals the reference computed edge by edge

#### Scenario: Heap per bound node
- **WHEN** a one-hop extend runs warm over 3,100 and 131,080 bound nodes
- **THEN** the heap allocated per extra bound node stays within the extend, projection, reducer and skip shell budgets and no native buffer is allocated per batch
