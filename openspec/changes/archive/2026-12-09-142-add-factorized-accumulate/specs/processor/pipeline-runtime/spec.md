## MODIFIED Requirements

### Requirement: Factorization preserved across streaming operators
Streaming operators SHALL preserve selections, multiplicity, factorization domains, and packed child slices of their input. Flatten SHALL expose one selected row of its group per output without copying vector data. Only the result collector and accumulate SHALL materialize rows. The root result collector SHALL be the only operator that expands a cross product of groups into rows, and it SHALL count each expanded row. An accumulate SHALL store factorized tuples without expanding them and SHALL count no flattened row.

#### Scenario: Unflat neighbours stay factorized
- **WHEN** an extend output passes through a filter on the bound node's flat columns
- **THEN** the neighbour group stays unflat with its packed slices, and no vector data is copied

#### Scenario: Multiplicity in results
- **WHEN** a result collector receives a batch with multiplicity greater than one
- **THEN** the result contains each tuple that many times, and the expansion is counted

#### Scenario: Accumulate counts no flattened rows
- **WHEN** a plan whose accumulate holds payloads of a flat group and an unflat group is executed with profiling
- **THEN** the accumulate's profile counts its output rows and zero flattened rows

### Requirement: Accumulate with unflat payloads
A regular accumulate SHALL map and execute when its payloads lie in unflat groups, as native `mapAccumulate` does. Payloads in one group, flat or unflat, SHALL be stored as that group's selected rows and scanned as dense batches into that group. Payloads in several groups SHALL be stored as factorized tuples, as native `FactorizedTable` stores them: one tuple per input batch, repeated per multiplicity, holding each flat payload's value and each unflat group's selected rows as one list. An input batch in which any group has no selected row SHALL store no tuple. The scan SHALL emit each stored tuple as one batch: the flat payloads in their single-state group, and each list whole in its own group. A list longer than its group's output chunk SHALL be emitted in pieces of that chunk's capacity, every combination of the pieces of a tuple's lists once. The scan SHALL return every tuple of the accumulate's input, multiplicity included, exactly once. An expressions scan SHALL read only flat payloads of a factorized table, one row per stored tuple; reading a list column SHALL fail at mapping as a planner invariant violation. An optional accumulate SHALL map the same way. A logical accumulate carries no mark, so no marked accumulate reaches mapping. A payload whose type has no supported vector layout SHALL fail at mapping with the stable `LBJ-processor-accumulate-factorized` diagnostic.

#### Scenario: Probe-to-build semi mask over a carried part
- **WHEN** a WITH query whose carried part feeds the probe side of a hash join is optimized with statistics that choose a probe-to-build semi mask, and is executed with 1 and 3 workers
- **THEN** it returns the result of the same plan without the semi mask

#### Scenario: Several unflat groups
- **WHEN** an accumulate whose payloads lie in a flat group and an unflat group, or in two unflat groups, is executed
- **THEN** its scan returns every tuple of the input once, and the plan returns the result of the same plan without the accumulate

#### Scenario: One batch per stored tuple
- **WHEN** an accumulate over a flat group and an unflat group receives batches whose unflat group selects several rows
- **THEN** its table holds one tuple per non-empty input batch, and its scan emits one batch per tuple whose unflat chunk selects that batch's rows

#### Scenario: Multiplicity repeats the tuple
- **WHEN** an accumulate over two unflat groups receives batches with multiplicity 2
- **THEN** its scan emits every stored tuple twice, each batch with multiplicity one, and the plan's result counts every row twice

#### Scenario: Lists longer than the scan's chunk
- **WHEN** a factorized table's lists are longer than the output chunks of its scan's pipeline
- **THEN** the scan emits every combination of list pieces once, and the result equals the result with chunks large enough for every list

#### Scenario: Empty groups store nothing
- **WHEN** an input batch's unflat group selects no row
- **THEN** the accumulate stores no tuple for that batch, and the result is unchanged

#### Scenario: Expressions scan over a factorized table
- **WHEN** a correlated optional leg's outer accumulate holds the flattened correlated node and an unflat group, and its expressions scan reads the correlated node's internal ID
- **THEN** the expressions scan emits one row per stored tuple, and the query returns the hand-derived rows with 1 and 3 workers

#### Scenario: Optional accumulate maps
- **WHEN** an unmarked optional accumulate over a node-table scan is mapped
- **THEN** mapping succeeds, as for a regular accumulate

#### Scenario: Optional accumulate stays deferred
- **WHEN** a logical accumulate is built
- **THEN** it holds only its accumulate type, its flat expressions, child and schema, so a marked optional accumulate cannot reach mapping
