# Spec Delta

## ADDED Requirements

### Requirement: Structural nested export foundation
Internally constructed results SHALL support recursive Arrow list, fixed-size-list, struct and dense-union fields with complete child schemas. Nested query binding and the published A0 logical-type set SHALL remain unchanged. A parameterless nested type ID SHALL be insufficient to construct an export schema.

#### Scenario: Internal nested stream
- **WHEN** an internally constructed batch contains LIST(INT64), ARRAY(STRING, 2), STRUCT(a BOOL, b LIST(INT64)) and UNION(i INT64, s STRING)
- **THEN** its stream schema uses list, fixed-size-list, struct and dense union with the declared children, and imported values equal the batch values

#### Scenario: Incomplete schema
- **WHEN** an internal export is requested with a nested type lacking child types, field names, array size or union member IDs
- **THEN** it fails before acquiring publication retains or handing out a stream

#### Scenario: Public support is unchanged
- **WHEN** a SQL query projects a nested property and the support matrix is regenerated
- **THEN** binding still refuses the query, no nested type-support class is raised, and structural foundation support is reported separately from A0 query-type claims

### Requirement: Nested buffers publish without conversion
A canonical nested result batch SHALL publish its parent and child value, offset, type-ID and validity buffers by retained views, with no nested-specific copy or native allocation during batch production. Existing scalar-leaf export rules SHALL continue to apply. Any selection gathering or slice normalization SHALL occur in result materialization, be counted, and never be repeated by export.

#### Scenario: Recursive address identity
- **WHEN** a canonical list-of-struct or dense-union result is exported
- **THEN** all parent and descendant buffers address their result-batch storage, every array length and offset range is bounded, and no nested interop copy is recorded

#### Scenario: Selected slice reaches a result
- **WHEN** selected nonzero-base nested input rows are collected into a result and exported
- **THEN** collection preserves row order and values, reports the result-copy bytes, and export adds no nested normalization copy

### Requirement: Recursive nested export ownership
Publication SHALL retain every referenced descendant until the owning array is released. Parent release SHALL release its child structures exactly once; a child already released by a conforming consumer SHALL not be released twice. Failure before handoff SHALL roll back every acquired retain. All existing cross-thread, cancellation, database-close and consumer-memory ownership rules SHALL apply recursively.

#### Scenario: Database closes before nested array
- **WHEN** an imported nested array stays live after its stream, query and database close
- **THEN** every descendant remains readable, CLIENT_RESULTS still accounts its bytes, and the final array release returns the bytes exactly once

#### Scenario: Partial recursive publication fails
- **WHEN** publication fails after retaining a parent and some descendants but before handing out an array
- **THEN** no partial array escapes, every acquired retain is released, copy counters are unchanged and live-export counts return to baseline

#### Scenario: Nested release stress
- **WHEN** nested arrays are released in reverse order, from foreign threads, by consumer GC, during cancellation, or on subprocess exit with live arrays
- **THEN** the existing bridge lifetime rules hold with no leak, double release, stale memory access or JVM shutdown while exports remain live

### Requirement: Nested export allocation bound
After schema setup and warmup, nested batch export SHALL allocate only a documented constant number of metadata shells per schema node and existing scalar-leaf copy buffers. Allocation SHALL not scale with parent rows or child values, and repeated child traversal SHALL allocate no heap arrays.

#### Scenario: Parent and child size scaling
- **WHEN** the same nested schema exports batches with 1024 and 16384 parents and independently varied child lengths
- **THEN** ThreadMXBean heap allocations stay within the documented schema-node allowance, and native allocation counters show no nested-specific batch allocation
