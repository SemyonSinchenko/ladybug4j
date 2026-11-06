# Spec Delta

## MODIFIED Requirements

### Requirement: Native evaluator families
Expression evaluation SHALL be organized by the native `v0.22.1` evaluator families: literal, reference, function, case, path, node/rel pattern, lambda parameter, and list lambda. Literal, reference, function, node/rel pattern, lambda parameter and list lambda evaluators are implemented for the declared query subset. Every other family SHALL exist as a placeholder that fails with a stable unsupported-feature diagnostic when an evaluator is created, before any buffer is allocated.

#### Scenario: Implemented families evaluate
- **WHEN** an expression tree of literals, column references, implemented functions and node or relationship values is evaluated
- **THEN** each node is evaluated by the evaluator of its native family and produces the native result

#### Scenario: Placeholder family fails before allocation
- **WHEN** an evaluator is requested for a case or path expression
- **THEN** creation fails with the stable unsupported-feature diagnostic of that family, and the memory governor records no reservation

## ADDED Requirements

### Requirement: Node and relationship value assembly
The node/rel pattern evaluator SHALL assemble a value by evaluating its children (`_ID`, the label, the properties, and for a relationship the endpoint IDs) and writing them as fields of one NODE or REL vector through the shared struct-pack definition. The value SHALL be null exactly where its `_ID` is null. Mixed flat and unflat children SHALL follow the existing flat broadcast rule.

#### Scenario: Value of a node with null properties
- **WHEN** node values are assembled for rows whose `name` property is null and whose table lacks the `age` property
- **THEN** each value is valid, its `name` and `age` fields are null, and its other fields equal the scanned properties

#### Scenario: Relationship value from a flat source
- **WHEN** relationship values are assembled after an extension whose bound node ID is flat and whose neighbor IDs and properties are unflat
- **THEN** each row's `_SRC` is the broadcast bound ID and every other field is that row's value, under all, indexed and bitmask selections

#### Scenario: Null internal ID
- **WHEN** a value is assembled over an `_ID` child with a null row
- **THEN** that row's value is null

### Requirement: Label operation
`_LABEL` of a multi-table value SHALL be computed by one LABEL definition over the internal ID and a STRING list constant indexed by table ID, as native's `Label` operation. A table ID outside the list SHALL fail deterministically with an invariant diagnostic and publish no row.

#### Scenario: Label by table ID
- **WHEN** LABEL is evaluated over internal IDs of tables 0 and 2 with the constant `['A', '', 'C']`
- **THEN** it returns `A` and `C`, the same in the row reference evaluator and every execution tier

### Requirement: Value assembly allocation
After warmup, assembling node and relationship values SHALL allocate no Java objects per row and no native memory per steady-state batch; it SHALL reuse the result vector and its child vectors across batches.

#### Scenario: Warm value batches
- **WHEN** node and relationship values with STRING, LIST and INT32 properties are assembled over warmed batches of varying row counts inside warmed capacity
- **THEN** the per-thread allocated bytes stay within the documented per-batch constant, independent of the row count
