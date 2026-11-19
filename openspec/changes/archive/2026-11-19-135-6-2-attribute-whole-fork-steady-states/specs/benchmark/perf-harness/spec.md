# Spec Delta

## MODIFIED Requirements

### Requirement: Code generation facts per query and mode
Per query and mode, the result SHALL record the regions that ran generated, the regions that fell back with their reasons, the total compile time, the cache hits, misses and timeouts, and the C2 compilations of generated classes, split into cold, warm-up and measured phases, with the time from the fork's start to the first one.

#### Scenario: Eager mode compiles
- **WHEN** a query with an eligible region runs in mode `eager`
- **THEN** its result records that region as generated with a nonzero compile time and one cache miss in the cold phase

#### Scenario: Interpreted mode compiles nothing
- **WHEN** a query runs in mode `interpreted`
- **THEN** its result records no generated region, zero compile time, no cache event, and no C2 compilation of a generated class

#### Scenario: Generated stages are hidden classes
- **WHEN** C2 compiles a generated stage class, whose name in the compilation event carries the hidden-class suffix `/0x...`
- **THEN** the C2 count of generated classes for that phase includes the compilation
