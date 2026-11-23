## MODIFIED Requirements

### Requirement: Configurable bounded capacity
Each chunk and vector SHALL have a positive checked capacity, with 2,048 as the compatibility default. The execution vector capacity SHALL be an execution parameter of the execution options, a power of two in [1,024, 65,536] whose default is the contract constant `Limits.DEFAULT_VECTOR_CAPACITY` (2,048); it is not a user setting, and only benchmarks and tests set it. Main code MUST read the capacity from the execution options or from the capacity of the chunk it is given, never from the contract constant directly, outside the options default. Storage decode windows and format windows (the chunked-node-group capacity, committed version vectors, CSR header windows) SHALL stay independent of it. Logical counts, selections, slices, and writes MUST remain within capacity, and generated behavior MUST treat capacity as runtime or versioned configuration rather than an unkeyed constant.

#### Scenario: Default and non-default capacities
- **WHEN** equivalent chunks are created with the default capacity and a supported non-default capacity
- **THEN** both enforce their declared bounds and produce equivalent logical behavior

#### Scenario: Capacity arithmetic overflows
- **WHEN** a requested capacity, element width, offset count, or aligned byte size overflows or exceeds the memory limit
- **THEN** allocation is rejected before reserving or accessing memory

#### Scenario: The capacity comes from the execution options
- **WHEN** the main sources are scanned for reads of `Limits.DEFAULT_VECTOR_CAPACITY`
- **THEN** only the execution options' default and the native release geometry text read it

#### Scenario: Scans at a non-default capacity
- **WHEN** a fixture node table and a relationship expansion are scanned with output chunks of 1,024, 2,048, 4,096 and 16,384 rows, including a node range aligned to the chunked-node-group capacity but not to the larger capacities
- **THEN** every scan returns the same rows, and no batch exceeds its chunk's capacity

#### Scenario: Suites at the measured capacities
- **WHEN** the capacity test task runs the graph, processor, codegen and main suites with the default capacity set to 1,024 and to 16,384
- **THEN** every test passes, and a test that depends on the default capacity pins it explicitly
