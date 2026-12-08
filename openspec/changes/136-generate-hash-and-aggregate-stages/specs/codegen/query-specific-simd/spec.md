# Spec Delta

## ADDED Requirements

### Requirement: Operator stages for hash, aggregate and top-k operators
The hash aggregate and distinct sinks, the simple aggregate sink, the hash-join build sink, the hash-join probe of every join mode, and the top-k sink SHALL each be able to run their per-type row work as a generated operator stage, lowered after pipeline cutting from the operator's key, aggregate and order schema. The operator SHALL stay a visible physical operator, and the physical plan explain text SHALL be identical in every compilation mode.

#### Scenario: Each operator gets a stage
- **WHEN** a grouped aggregate, a `DISTINCT`, an ungrouped aggregate over a computed argument, an inner, left, mark and count hash join, and an `ORDER BY ... LIMIT` are prepared in eager mode over supported types, with the optimizer rule `GeneratedTopK` enabled
- **THEN** the code generation report lists an operator stage for each aggregate, distinct, build, probe and top-k sink with status `GENERATED`, and the physical plan explain text equals the interpreted mode's

#### Scenario: Full sort keeps its interpreted path
- **WHEN** an `ORDER BY` without a limit, or one whose window overflows, is prepared in eager mode
- **THEN** no operator stage is built for its sink, and the report shows no stage line for it

### Requirement: Ungrouped aggregates update interpreted unless fused
An ungrouped aggregate SHALL update its aggregates through the interpreted one-entry paths unless its argument is fused (requirement "Fused aggregate arguments"); its `DISTINCT` arguments SHALL still be hashed by a stage.

#### Scenario: Ungrouped aggregate over columns keeps its interpreted update
- **WHEN** `MATCH (n:T) RETURN min(n.x), max(n.x), sum(n.x)`, whose arguments are plain columns, is prepared in eager mode
- **THEN** no operator stage is built for its sink, and the report shows no stage line for it

### Requirement: Top-k stage is opt-in
The top-k sink SHALL get a generated stage only when its order-by carries the mark of the opt-in optimizer rule `GeneratedTopK`; an unmarked top-k sink SHALL run its interpreted pre-filter and encode in every compilation mode.

#### Scenario: Top-k stage needs the rule
- **WHEN** an `ORDER BY ... LIMIT` is prepared in eager mode without `GeneratedTopK`, and again with it
- **THEN** without the rule no operator stage is built for its sink and the report shows no stage line for it; with the rule the report shows `TOPK` with status `GENERATED`; both return the same rows

### Requirement: Operator stages borrow the operator's worker state
An operator stage SHALL read and write the operator's own worker-local state (hash-table partitions, aggregate state areas, key and row buffers, top-k runs) in the layout the interpreted operator uses, and SHALL own no state of its own beyond scratch arrays sized at worker setup. Table mechanics with no per-type work SHALL run the one shared implementation on both paths.

#### Scenario: Same state after the same batches
- **WHEN** the same batches are consumed by one worker's sink once interpreted and once generated
- **THEN** both workers hold byte-identical entry hashes, key buffers and aggregate state areas, and the same top-k run rows in the same order

#### Scenario: Borrow only
- **WHEN** an execution whose sinks and probe run generated ends by success, error or cancellation
- **THEN** every lease count equals the count before the stages first ran, and the scope reports no leak

### Requirement: Fused aggregate arguments
When the expression region that directly feeds a hash or simple aggregate computes a column used only as the argument of non-`DISTINCT` aggregates, the argument's chunk is the sink's only unflat input chunk, and no filter of the region follows the projection, the aggregate's operator stage SHALL include that region and SHALL compute the argument inside its update loop without writing it to a vector. A column that fails one of these conditions SHALL stay written.

#### Scenario: Argument is not materialized
- **WHEN** `MATCH (t:T) RETURN t.g, sum(t.amount * $fx), sum(CASE WHEN t.x > 0 THEN t.x ELSE 0 END)` runs in eager mode
- **THEN** the report shows both argument expressions inside the aggregate's stage, the projected argument columns are never written, and the results equal the interpreted results

#### Scenario: Shared column stays materialized
- **WHEN** a projected column is both a group key and an aggregate argument
- **THEN** the region writes the column, and the aggregate stage reads the written column

### Requirement: Fused unit
The region and the aggregate stage of fused arguments SHALL be compiled, bound and switched as one unit: a worker's sink SHALL update fused exactly on the batches its region evaluates generated, and a region that falls back SHALL make the unit interpreted.

#### Scenario: Adaptive switch keeps results
- **WHEN** a grouped aggregate with fused arguments runs in adaptive mode with a zero time budget until its region runs generated
- **THEN** every execution, before and after the switch, returns the interpreted rows

#### Scenario: Region fallback covers the sink
- **WHEN** a fused argument contains a node without a generated form
- **THEN** the region and the aggregate both run interpreted, and the report shows the region's fallback reason on both lines

### Requirement: Operator stage error order
A generated operator stage SHALL fail exactly when the interpreted operator fails on the same input, with the same error. An error of a fused aggregate argument SHALL outrank an aggregate overflow of the same batch, as the interpreted projection raises before the update runs, and among overflows the first in state-area order SHALL be reported.

#### Scenario: Argument error outranks an overflow
- **WHEN** a batch overflows `SUM` at row 10 and its fused argument `10 / x` fails at row 50
- **THEN** the generated stage reports the division error of row 50, as the interpreted path does

#### Scenario: Overflow order
- **WHEN** several entries of one batch overflow in a generated grouped `SUM` and `COUNT`
- **THEN** the overflow reported equals the interpreted path's, the first in area order and sums before counts within an area

### Requirement: Operator stages follow the compilation modes
Operator stages SHALL follow the interpreted, eager, tiered and adaptive modes of regions. In adaptive mode an operator stage SHALL be requested by the measured-time trigger over the operator's own per-batch work, and SHALL be adopted by a worker only at a morsel boundary. Compilation never happens in interpreted mode, and a fallback MUST NOT change results or fail the query.

#### Scenario: Short query never compiles an operator stage
- **WHEN** a grouped aggregate whose sink spends less time than the adaptive budget runs once in adaptive mode
- **THEN** no compilation is requested and every batch runs the interpreted sink

#### Scenario: Switch at a morsel boundary
- **WHEN** an aggregate sink's stage is published while 4 workers consume a scan with morsels left in adaptive mode
- **THEN** each worker adopts it at a morsel boundary into the same worker state, no morsel runs on both paths, and the result equals the interpreted result

#### Scenario: Unsupported schema falls back
- **WHEN** an aggregate's key or argument type, or a fused argument node, has no generated form
- **THEN** the operator runs interpreted, and the report names the operator and the fallback reason

### Requirement: Operator stage verification
In verification mode each generated operator stage SHALL be checked against the interpreted operator on every batch: key hashes per tuple, the top-k pre-filter's kept rows and encoded records, and the aggregate update by running both updates from the same entry state and comparing every entry's resulting state and any overflow, keeping the interpreted result. A mismatch SHALL fail the query with a diagnostic naming the operator.

#### Scenario: Injected wrong aggregate result
- **WHEN** a grouped aggregate runs in verification mode with the wrong-result fault injected into its stage
- **THEN** the query fails with a verification error naming the aggregate operator

#### Scenario: Clean verification run
- **WHEN** the LDBC regression plan fragments and the aggregate, distinct, join and top-k native-oracle queries run in eager and verification modes
- **THEN** every result multiset equals the interpreted and native results, and no verification error is raised

### Requirement: Operator stage cache key, report and profile
An operator stage's cache key SHALL cover the operator kind, its key, argument and order schema with types and nullability, the aggregate functions with their `DISTINCT` flags, sort directions and null placement, fused argument nodes, and every input of the region cache key. The report and the profile SHALL show each operator stage's status, cache status, class size, compile time and generated rows.

#### Scenario: Schema separates keys
- **WHEN** the same grouped query is compiled with `min(x)` and with `max(x)`, and a top-k ascending and descending
- **THEN** each pair has different cache keys

#### Scenario: Generated rows counted
- **WHEN** a generated aggregate sink consumes 10,000 selected rows with 1 and with 4 workers
- **THEN** the profile reports 10,000 generated rows for the operator stage

### Requirement: Operator stage allocation
A generated operator stage SHALL allocate no Java object per row and no heap array or native buffer per steady-state batch; allocation SHALL happen only where the interpreted operator allocates, at chunk, directory, run and string-store growth.

#### Scenario: Sink and probe budgets
- **WHEN** warmed generated aggregate, distinct, build, probe and top-k stages process further same-shape batches
- **THEN** per-thread allocated heap bytes per batch stay within the shell budget of the interpreted operator's allocation test

## MODIFIED Requirements

### Requirement: Adaptive compile trigger by measured time
In adaptive mode a region or operator stage SHALL start on the build-time kernels or the interpreted operator and SHALL request its compilation once the measured time its own scalar operators or its own per-batch operator work spent on interpreted batches, without the input they pulled, summed over every execution of its prepared statement, reaches the adaptive time budget (default 200 ms). A cached stage SHALL start generated. Adaptive mode MUST NOT compile at prepare or make an execution wait.

#### Scenario: Short query never compiles
- **WHEN** a statement whose eligible region spends less interpreted time than the budget is executed once in adaptive mode
- **THEN** no compilation is requested, every batch runs on the build-time kernels, and the result equals the interpreted result

#### Scenario: Long execution requests compilation
- **WHEN** an execution's eligible region spends more interpreted time than the budget in adaptive mode
- **THEN** exactly one compilation is requested for the region during that execution, and the execution does not wait for it

#### Scenario: Time accumulates over executions
- **WHEN** a prepared statement whose region spends 40 % of the budget per execution under a deterministic test clock is executed three times in adaptive mode
- **THEN** the third execution requests the compilation, and the first two request none

#### Scenario: Stage already cached
- **WHEN** a statement is prepared in adaptive mode while the stage cache holds a successfully compiled stage for its region's key
- **THEN** the region runs generated from its first batch, and no compilation is requested

#### Scenario: Prepare does not compile
- **WHEN** a statement with an eligible region is prepared in adaptive mode on a cold cache
- **THEN** no source is rendered or compiled at prepare, and the explain report shows the region eligible with cache status `NOT_COMPILED`, its measured time and its budget

#### Scenario: Operator stage measures only its own work
- **WHEN** a hash-join probe whose input pipeline is slow and whose own probe work is below the budget runs in adaptive mode under a test clock
- **THEN** no compilation is requested for the probe's stage, and the profile shows only the probe's own measured time
