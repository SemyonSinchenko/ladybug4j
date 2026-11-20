## MODIFIED Requirements

### Requirement: State ownership classification
The contracts SHALL classify state as immutable plan/configuration, statement-retained, execution-global, worker-local, batch-local, or durable. Statement-retained state is owned by a prepared statement and outlives each of its executions: an execution takes it exclusively, and it is released when the statement or the database closes, or earlier on memory pressure or a failed execution. Every public contract SHALL record all classifications it participates in and document the lifetime boundary that governs each classification.

#### Scenario: Every contract states its ownership class
- **WHEN** public contracts are compared with their support entries and documentation
- **THEN** every contract has an explicit ownership set, including an explicitly empty set where it owns no state, and its documentation names the corresponding lifetime boundaries

#### Scenario: Statement-retained chunks are classified
- **WHEN** the ownership set of the contract that holds the data chunks a prepared statement retains across executions is read
- **THEN** it includes the statement-retained class, and its documentation names the prepared statement as their owner and the statement's close as the boundary that releases them

### Requirement: Execution-flow and code-generation contracts
The contract graph SHALL preserve the native order parser, binder, logical planner, optimizer, physical mapper, and pipeline decomposition. Generated code SHALL run only after physical mapping, in one of two forms: fused evaluator stages (`StageIR` and `CompiledStage`) inside an already mapped physical pipeline, or kernels borrowed by a named, visible physical operator that owns its state, namely extend, recursive extend, hash, aggregate, and top-k. A borrowed kernel SHALL own no state and no buffer. CSR expansion, index lookup, hash, aggregate, sort, and storage access SHALL remain named physical-operator contracts.

#### Scenario: Contract graph does not permit code generation to bypass planning
- **WHEN** the architecture map and public contract references are inspected
- **THEN** `CompiledStage` and every borrowed kernel are reachable only from the pipeline/code-generation boundary or from their owning physical operator after physical mapping, and no contract substitutes for parsing, binding, logical planning, optimization, or physical mapping

#### Scenario: Reusable operators stay visible
- **WHEN** the physical-operator contract inventory is inspected
- **THEN** CSR expansion, index lookup, hash, aggregate, sort, and storage access are represented as named physical operator kinds rather than members of `CompiledStage`

#### Scenario: Borrowed kernel behind a visible operator
- **WHEN** an extend, recursive extend, hash, aggregate, or top-k operator runs a generated kernel
- **THEN** `EXPLAIN` shows that operator, the operator owns the state and buffers the kernel reads and writes, and the kernel retains none of them after its call
