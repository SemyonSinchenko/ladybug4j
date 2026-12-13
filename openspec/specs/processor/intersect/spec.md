# intersect Specification

## Purpose

Executes worst-case optimal intersections: one sorted build per key node and a probe that intersects the builds' neighbour lists, keeping every pair of equal IDs, so cycles close without hash-join closures. Resource and spill rules are those of processor/pipeline-runtime "Operator resource contract" and "Operator spill contract".

## Requirements

### Requirement: Intersect maps to sorted builds and an intersecting probe
The physical mapper SHALL map a logical intersection to one build sink per key and one intersect probe operator. Each build SHALL be keyed by its key node's internal ID and SHALL store, per build tuple, the intersect node's IDs as a list sorted by table ID and then offset, with the build's other expressions as payload. Each build SHALL end its own pipeline, which finishes before the probe's pipeline starts.

#### Scenario: Builds finish first
- **WHEN** an intersection plan is mapped and executed
- **THEN** each build sink ends its own pipeline, and those pipelines finish before the probe's pipeline starts

### Requirement: Intersect probe output
The intersect probe SHALL read every key flat, collect every build tuple of each key, and intersect the lists of each combination of build tuples, one per build. It SHALL write the common IDs and each build's payload at the matched positions into the intersect group, the new unflat group of the logical schema, and SHALL leave the probe's own groups unchanged.

#### Scenario: Triangles
- **WHEN** `MATCH (a)-[:K]->(b)-[:K]->(c), (a)-[:K]->(c) RETURN a.id, b.id, c.id` is executed with a plan closing the cycle through an intersection over a graph with triangles, self-loops, nodes without neighbours, and a node whose neighbours span several build batches
- **THEN** the rows equal those of the same query planned with a hash-join closure, with 1 and 4 workers

#### Scenario: Empty lists and missing keys
- **WHEN** a probe key has no build tuple in some build, or two lists have no common ID
- **THEN** the probe tuple produces no row and no empty batch is emitted

### Requirement: Intersection keeps every pair of equal IDs
For each combination of build tuples, the probe SHALL emit one row for every choice of one position per list at which all lists hold the same ID: a run of `n` equal IDs in one list and `m` in another SHALL give `n × m` rows. Build tuple multiplicity SHALL reach the result as in a hash join. A combination whose rows exceed one batch SHALL continue in later batches.

#### Scenario: Parallel edges
- **WHEN** a graph has edges `1→2` once, `2→3` twice and `1→3` twice, and `MATCH (a)-[e1:K]->(b)-[e2:K]->(c), (a)-[e3:K]->(c) RETURN count(*)` runs with an intersection plan
- **THEN** it returns 4, as the hash-join closure does

#### Scenario: Cross product larger than a batch
- **WHEN** two lists hold one ID repeated so often that its pairs exceed the vector capacity
- **THEN** every pair is emitted once, over several batches, each of at most the vector capacity

### Requirement: Intersection over sorted lists in place
The probe SHALL intersect a combination's lists smallest first, finding each ID of the smallest list in every other list by a search from that list's cursor over the IDs read in place from the build's list store, never copying the lists.

#### Scenario: Skewed lists
- **WHEN** triangles are counted over a graph where one node's list of about 3,000 neighbours, spanning several build batches, is intersected with lists of three or four neighbours, and balanced lists are intersected elsewhere in the same graph
- **THEN** the rows equal those of the hash-join closure and a brute-force count over the edges

#### Scenario: Allocation budget
- **WHEN** an intersection runs over a growing number of probe tuples in steady state
- **THEN** the per-batch heap allocation stays within the batch-shell budget of processor/pipeline-runtime "Operator resource contract"

### Requirement: Intersect builds spill and the intersect reads them back
With spilling on, each intersect build SHALL spill partition runs as a hash-join build does (processor/id-hash-join "Join build spills partition runs"). An intersect SHALL NOT drive probe passes: at its pipeline's start it SHALL load each spilled build's whole table back, and a table that does not fit SHALL fail with `LBJ-processor-memory-limit`, leaving no spill file or lease.

#### Scenario: Spilled builds read back or fail cleanly
- **WHEN** an intersection's builds exceed small query limits with a spill directory
- **THEN** the builds spill runs, and each execution either returns the same rows as without spilling or fails with `LBJ-processor-memory-limit`, leaving no spill file, lease, or pinned byte
