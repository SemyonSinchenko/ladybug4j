# storage-fixtures Specification

## Purpose

Rules for committed native fixtures and the storage test harness: manifest provenance, per-family coverage checklists, native-oracle comparisons, differential suites, in-memory test sources, and focused measurements.

## Requirements

### Requirement: Fixture manifest provenance
Every committed native fixture set SHALL live under `fixtures/native-v49/` with a compatibility manifest that records the Ladybug tag, storage version, ABI, byte order, page and vector geometry, node-group geometry, checksum mode, generator and checker commands, oracle binary or asset with its SHA-256, source provenance, expected facts, and fixture hashes. A fixture without a manifest entry, or whose hash differs from it, MUST fail the fixture verification before any test uses it.

#### Scenario: Fixture provenance is checked
- **WHEN** compatibility fixtures run in CI
- **THEN** each consumed fixture is associated with a manifest that records tag `v0.22.1`, storage version 49, its other required native-format parameters, its expected facts, and a matching checksum

#### Scenario: Hash mismatch is rejected
- **WHEN** a fixture file differs from its manifest hash
- **THEN** verification fails before any test uses it

### Requirement: Fixture coverage checklists
Each fixture family SHALL keep its required-case checklist in its manifest, and verification SHALL fail before the family's capability is advertised when a listed case is absent or unused by a test: WAL `coverage` in `wal/wal-manifest.json`, node-scan `coverage.checks` in `node-scan/node-scan-manifest.json`, CSR `coverage.checks` in `csr-scan/csr-scan-manifest.json`, and index `requiredCases` in `indexes/index-manifest.json`, all under `fixtures/native-v49/`.

#### Scenario: WAL checklist
- **WHEN** WAL fixture verification runs
- **THEN** every case listed in `fixtures/native-v49/wal/wal-manifest.json` `coverage` (every native record type, both checksum modes, all eight checksum remainders, each value-support, tail, and checkpoint class, and the negative classes including an unknown type, an impossible length, and checksum corruption) has a fixture with its expected boundaries, or W0 is not advertised

#### Scenario: Node-scan and CSR checklists
- **WHEN** node-scan and CSR fixture verification runs
- **THEN** every check listed in the two manifests' `coverage.checks` is satisfied by a fixture consumed by a test, semi-mask scans, parent selection forms, and neighbour masks are covered by the scan tests, and a missing case fails before the node-scan or CSR capability is advertised

#### Scenario: Index checklist
- **WHEN** index fixture verification runs
- **THEN** every entry of `requiredCases` in `fixtures/native-v49/indexes/index-manifest.json` (hash headers, slots and chains, single- and multi-node ART trees, negative and minimum `INT64` ART keys, `0x01`-escaped string keys, a one-key tree, a multi-page ART, duplicate keys, key types, and negative mutations) is present and used, or the index capability is not advertised

#### Scenario: Multi-segment string fixture records its native facts
- **WHEN** the multi-segment string fixture is verified
- **THEN** its manifest records the build recipe, the per-segment value counts and segment boundaries of the string column as written by native, and the expected aggregate facts, and the verification checks that the column has more than one segment

### Requirement: Catalog fixture coverage
Catalog fixtures SHALL record in their manifest the expected schema facts, and SHALL cover the complete benchmark schema, every on-disk entry kind, each supported logical type including the parameterized and doubly nested types, indexes present and absent, both relationship directions (the two per-direction CSR collections of each stored relationship table), corrupt references, unknown entry tags, and page-spanning metadata.

#### Scenario: Required coverage is incomplete
- **WHEN** a required entry kind, type, direction, or negative case lacks a fixture
- **THEN** fixture verification fails before the catalog read capability is advertised

### Requirement: Codec fixture coverage
Node-scan manifests SHALL record each segment's codec and codec parameters as read from native metadata (bit width, sign flag and offset for bit-packing; exponent, factor, exception count and capacity, and child codec for ALP; raw `INT64` values and native value text for timestamps), and verification SHALL fail when a required native-written form is missing.

#### Scenario: Integer and exact numeric forms
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if any integer width lacks a constant, a bit-packed and an uncompressed chunk with nulls; `SERIAL` a constant and a bit-packed chunk; `INT128` an uncompressed, a constant, a bit-packed segment above width 64, one with a frame of reference, or nulls in a bit-packed segment; `UINT128` an uncompressed segment with nulls; or any decimal physical width a bit-packed segment with negative values and a constant segment

#### Scenario: Floating forms
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if either floating type lacks an uncompressed segment, a constant segment, an ALP segment with a bit-packed child, an ALP segment with a constant child, an ALP segment without exceptions, an ALP segment whose exceptions span more than one page, or nulls in an ALP segment

#### Scenario: Timestamp forms
- **WHEN** node-scan fixture verification runs
- **THEN** it fails if any timestamp type lacks a bit-packed segment with a frame of reference, a constant segment, nulls in a bit-packed segment, or a value before the epoch; if `TIMESTAMP` lacks an uncompressed segment; or if no chunked group can be skipped by a timestamp window

### Requirement: Nested column fixture coverage
Committed LIST, ARRAY, STRUCT, MAP, and UNION fixtures SHALL record generator, hashes, and native expected values, and cover nested children, nulls, empty and long lists, variable-width leaves, segment boundaries, fixed-size arrays, nonconsecutive native ranges, null parents over stored field bytes, null fields, nested structs, lists of structs, maps with null and repeated keys, unions of every member with nulls, and same-typed members, with deterministic malformed derivatives.

#### Scenario: Clean clone verification
- **WHEN** fixture verification runs from a clean clone without an oracle executable
- **THEN** every required case has verified manifest evidence and the nested scan tests pass without invoking native code

### Requirement: Mid-scale fixture
The corpus SHALL include one LDBC-shaped mid-scale database generated by the pinned oracle release, spanning multiple node groups and CSR node groups, with dictionary-heavy string columns, null-bearing columns, relationship tables in both stored directions with property columns, and at least one hub whose list exceeds one output batch. Its manifest SHALL record native aggregate facts, degrees, and expansion checksums that the node-scan and CSR tests verify.

#### Scenario: Mid-scale scans and expansions match expected facts
- **WHEN** every node table of the mid-scale fixture is fully scanned and its recorded bound node sets are expanded and counted
- **THEN** row counts, null counts, value checksums, degrees, child counts, and neighbor-ID checksums equal the manifest's recorded native facts

### Requirement: Native-oracle comparisons
Decoded catalogs, node-column scans, and CSR expansions and degrees SHALL be validated against captured native oracle output for the fixture databases: schema output (`show_tables` and declarations) for table names, counts, kinds, property types, primary keys, directions, multiplicities, and index declarations; query results for values, nulls, deleted-row exclusion, projections, and string bytes; and expansions over persisted directions, self edges, high-degree lists, and checkpointed deletes.

#### Scenario: Catalog agrees with native output
- **WHEN** the fixture database catalog is decoded and compared with captured native `show_tables` output
- **THEN** every table, property, direction, and index declaration matches the native result exactly

#### Scenario: Scans and expansions agree with the native oracle
- **WHEN** fixture scans and expansions are compared with captured oracle queries for the same columns, bound nodes, and direction
- **THEN** projected values, nulls, deleted-row exclusion, string bytes, neighbor IDs, relationship IDs, and property values match exactly

### Requirement: Native-versus-rebuilt index differential
The index tests SHALL compare native and rebuilt equality and range results with native oracle results for existing, missing, duplicate, null, minimum, maximum, string, and date keys, including corrupt index files, and SHALL verify that query results agree regardless of access path.

#### Scenario: Equality and range differential
- **WHEN** native and rebuilt indexes are queried for existing, missing, duplicate, null, minimum, and maximum keys, and ordered indexes with inclusive, exclusive, open, inverted, and capped bounds
- **THEN** the returned visible offsets agree exactly

#### Scenario: Corrupt index negatives
- **WHEN** a derived fixture corrupts a header, slot, chain, page range, or tree node
- **THEN** the index read fails deterministically and no fallback is silently substituted while the capability gate is open

#### Scenario: Access paths agree
- **WHEN** the same logical predicate is served through `NATIVE`, `REBUILT`, and `SCAN`
- **THEN** the final visible row sets and query results agree

### Requirement: Statistics fixture
A small native database with the benchmark schema and seeded skewed data SHALL be generated reproducibly by the released oracle. Its manifest SHALL record row and edge counts, native distinct-value estimates, native column minimums and maximums, and native `EXPLAIN LOGICAL` cardinalities for the queries the estimator tests use. `check` SHALL verify it against its manifest without invoking a native binary; an explicit opt-in task SHALL regenerate the facts.

#### Scenario: Fixture check
- **WHEN** `check` runs
- **THEN** the statistics tests verify the committed fixture against its manifest hashes and recorded facts without invoking a native binary

#### Scenario: Opt-in regeneration
- **WHEN** the explicit opt-in regeneration task runs
- **THEN** it regenerates the facts from the released oracle and they equal the manifest

### Requirement: Focused hot-path measurement
The project SHALL provide a focused microbenchmark suite with pinned versions and bounded parameters that runs locally in minutes, covering per-row accessor versus batch-view loops, selection iteration, and lifetime-mode cost, and reporting time and allocation per operation with their exact scope. Results used to justify a decision SHALL state machine, JDK, parameters, and that they are smoke-scope.

#### Scenario: Bounded local run
- **WHEN** the suite's standard smoke command runs on a developer machine
- **THEN** it completes within its documented time bound and reports time and allocation per operation for each case

#### Scenario: Results recorded with scope
- **WHEN** results are used to justify a design or policy decision
- **THEN** the recorded results state machine, JDK, parameters, and that they are smoke-scope measurements

### Requirement: Nested in-memory test sources
Test-only in-memory sources SHALL construct nested columns from complete parameterized types and freeze input objects into primitive buffers and child metadata before scanning. Nested test scans SHALL use the production vector hierarchy and shared copy operations without allocating objects per value.

#### Scenario: Builder input is detached
- **WHEN** a nested test column is built, its caller-owned input collections are mutated, and it is scanned repeatedly
- **THEN** the original frozen values are returned with independent parent selection and the steady-state scan allocation budget holds

#### Scenario: Nested query support uses the same vectors
- **WHEN** a query-admitted LIST, ARRAY, STRUCT, MAP or UNION property from an in-memory or native catalog is projected
- **THEN** it evaluates through the same production nested vectors and returns the declared values
