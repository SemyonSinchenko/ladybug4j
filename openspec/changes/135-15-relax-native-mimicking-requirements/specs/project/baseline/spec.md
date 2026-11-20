## ADDED Requirements

### Requirement: Permanent compatibility suite areas
The compatibility tier SHALL be bounded to a named permanent suite: format and
primitive serialization, WAL inspection, codecs, node columns, CSR, indexes,
catalog, a bounded end-to-end query set, and a semantic oracle area. The semantic
oracle area holds the tests that assert native-captured parser, binder, function,
expression, planner, or optimizer facts; a new native-captured assertion there SHALL
cover only a case where native behavior is the open question, such as error text,
null ordering, and overflow. A new test outside these areas that needs a database only
for input data SHALL use the in-memory test sources and read no native fixture.

#### Scenario: Suite membership is explicit
- **WHEN** a test class asserts native-captured expected values
- **THEN** it belongs to one named area of the permanent suite, and the end-to-end query set lists its queries

#### Scenario: Input-only data comes from in-memory sources
- **WHEN** a new unit or golden test class needs a database only to obtain input data
- **THEN** it builds that database from the in-memory test sources and reads no native fixture

## REMOVED Requirements

### Requirement: Permanent compatibility suite
**Reason**: Its migration marks lived in the removed test tier inventory.
**Migration**: None; the suite's areas move to "Permanent compatibility suite areas".

### Requirement: Test tier inventory
**Reason**: No committed file holds the inventory, and the tiers are defined by the project guide and the permanent compatibility suite.
**Migration**: None.

### Requirement: Semantic oracle area
**Reason**: Its only rule was an inventory mark for a migration review; the area itself is defined in "Permanent compatibility suite areas".
**Migration**: None; the area's scope moves to "Permanent compatibility suite areas".
