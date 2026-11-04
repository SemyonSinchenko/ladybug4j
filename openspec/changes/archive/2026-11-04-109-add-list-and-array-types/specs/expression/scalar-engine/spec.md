# Spec Delta

## MODIFIED Requirements

### Requirement: Native evaluator families
Expression evaluation SHALL be organized by the native `v0.22.1` evaluator families: literal, reference, function, case, path, node/rel pattern, lambda parameter, and list lambda. Literal, reference, function, lambda parameter and list lambda evaluators are implemented for the declared query subset. Every other family SHALL exist as a placeholder that fails with a stable unsupported-feature diagnostic when an evaluator is created, before any buffer is allocated.

#### Scenario: Implemented families evaluate
- **WHEN** an expression tree of literals, column references, and implemented functions is evaluated
- **THEN** each node is evaluated by the evaluator of its native family and produces the native result

#### Scenario: Placeholder family fails before allocation
- **WHEN** an evaluator is requested for a case, path or pattern expression
- **THEN** creation fails with the stable unsupported-feature diagnostic of that family, and the memory governor records no reservation

## ADDED Requirements

### Requirement: List value semantics
The implemented list operations SHALL match pinned native values, null rules and errors. Constructors SHALL preserve null elements; extraction SHALL be 1-based with negative indices from the end and fail for zero or out-of-range indices. Slices SHALL use native inclusive normalized endpoints. IN SHALL use native LIST_CONTAINS semantics, where unmatched null elements do not turn false into null.

#### Scenario: Extraction errors
- **WHEN** [10,20] is extracted at indices 1, -1, 0 and 3
- **THEN** the first two values are 10 and 20, index zero fails with `List extract takes 1-based position.`, and index 3 fails with `list_extract(list, index): index=3 is out of range.`

#### Scenario: Native slice endpoints
- **WHEN** LIST_SLICE([10,20,30], 2, -1) and LIST_SLICE([10,20,30], 3, 1) execute
- **THEN** they return [20,30] and [] respectively

#### Scenario: Membership with nulls
- **WHEN** 2 IN [1,NULL], 1 IN [1,NULL] and NULL IN [1,NULL] execute
- **THEN** the values are false, true and null respectively

#### Scenario: Range endpoints and errors
- **WHEN** RANGE(1,3), RANGE(3,1,-1), RANGE(3,1), and RANGE(1,3,0) execute
- **THEN** they return [1,2,3], [3,2,1], [], and the native error `Step of range cannot be 0.` respectively

### Requirement: List lambda child domains
LIST_TRANSFORM and LIST_FILTER SHALL traverse selected parents and their elements in native order using bounded child batches, including lists larger than one batch. Parent captures SHALL broadcast from their owning row. Transform SHALL preserve child order and result nulls; filter SHALL keep only valid true predicate results. Null parents SHALL remain null and empty parents empty.

#### Scenario: Filter null predicate
- **WHEN** LIST_FILTER([1,NULL,3], x -> x > 1) executes
- **THEN** it returns [3] in that order

#### Scenario: Long captured list
- **WHEN** selected parents carry different thresholds and lists spanning several child batches
- **THEN** each filter uses its own parent's threshold, elements occur once in order and input parent selections remain unchanged

#### Scenario: First child error
- **WHEN** several parent lists contain failing lambda conversions
- **THEN** eager left-to-right expression evaluation reports the first failing expression and then its first selected parent and element in traversal order, with source and row context, and publishes no partial batch

### Requirement: List execution allocation and lifetime
List execution SHALL reuse governed output and traversal capacity, with no object per parent or element and no heap array or native allocation per warmed stable-capacity batch. Output size arithmetic SHALL be checked before allocation or writes. Child traversal SHALL observe cancellation between bounded child batches. Failure SHALL discard untransferred output and close all borrowed authority.

#### Scenario: Capacity is warm
- **WHEN** ThreadMXBean measures small and full batches and long lists inside pre-reserved capacity for constructors, extraction, comparison, transform and filter
- **THEN** heap allocation is within a documented schema-sized constant and native allocation, scope-registration and arena counters do not increase per batch

#### Scenario: Excessive output or cancellation
- **WHEN** RANGE or a constructor exceeds representable offsets or budget, or a long lambda is cancelled
- **THEN** a deterministic managed error occurs before invalid access and no partial result, leaked lease or retained page escapes

### Requirement: List reference and tier equivalence
The independent row reference evaluator SHALL call the same per-value definitions as generated list kernels, with independent selection, null and loop handling. Interpreted, eager and adaptive execution SHALL agree on values, validity, selections, copies and first errors, including when a list region has an explicit fusion boundary.

#### Scenario: Seeded nested differential test
- **WHEN** generated random list/array values with nulls, slices, flat captures and every selection form evaluate in the row reference, interpreted, eager and adaptive modes
- **THEN** all modes return equal typed values and errors, and adaptive switching happens only at the existing morsel boundary
