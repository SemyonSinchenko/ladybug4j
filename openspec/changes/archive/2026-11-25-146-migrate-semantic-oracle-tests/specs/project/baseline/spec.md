# Spec Delta

## MODIFIED Requirements

### Requirement: Catalog entries built in code
A catalog built in code for a schema SHALL equal, in every field the binder, planner, and storage read, the catalog that native Ladybug writes for the same DDL: table IDs, property IDs, column IDs, logical types, default expressions, primary key, relationship endpoints, multiplicities, stored directions, and the order in which the table set stores its entries.

#### Scenario: Built catalog matches native catalog
- **WHEN** the compatibility test builds in code the schema of a committed node-scan fixture and a committed CSR fixture and reads the native catalog of each fixture
- **THEN** the entries agree on table and property names, table IDs, property and column IDs, logical types, primary keys, relationship endpoints, multiplicities, and stored directions

#### Scenario: Shared test schemas match their native catalogs
- **WHEN** the compatibility test builds in code every shared test schema that binder, planner, optimizer, or `main` tests bind against in place of a native catalog fixture (the benchmark schema and each type-family schema) and reads the native schema-only catalog of the same DDL
- **THEN** the entries agree on every field listed above, including the full logical type of every property (decimal precision and scale, list element types, struct fields, map key and value types, union members), the `NEXTVAL` default of a SERIAL property, and the stored entry order

### Requirement: Semantic module tests read no native fixtures
Classes in the test and test-fixture sources of the binder, planner, optimizer, expression, function, codegen, and processor subprojects SHALL NOT read native fixture files, except classes on a committed exception list. Each entry SHALL state the native fact the class needs and name one open-question category of the semantic oracle area. A check run by `check` SHALL enforce this.

#### Scenario: New semantic test reads a native fixture
- **WHEN** a test or test-fixture class in one of those subprojects references a file under the native fixture tree and is not on the exception list
- **THEN** `check` fails and names the class and the fixture path

#### Scenario: Exception list is explicit
- **WHEN** the check runs on the committed tree
- **THEN** it reports each excepted class with its stated reason and category, and fails if an excepted class no longer references a native fixture

#### Scenario: Entry without an open-question category
- **WHEN** an exception entry names no category, or a category that is not one of the semantic oracle area's open-question categories
- **THEN** `check` fails and names the entry

### Requirement: Permanent compatibility suite areas
The compatibility tier SHALL be bounded to a named permanent suite: format and
primitive serialization, WAL inspection, codecs, node columns, CSR, indexes,
catalog, a bounded end-to-end query set, a query execution oracle area, and a semantic oracle area. The query execution oracle area holds the native-captured result sets of `processor/pipeline-runtime`: the aggregate, distinct, order-by, recursive extend, path value, optional match, and subquery oracles; a new capture there SHALL cover a query shape whose native result is the open question, not a shape a self-contained test can state. The semantic
oracle area holds the tests that assert native-captured parser, binder, function,
expression, planner, or optimizer facts; a native-captured assertion there SHALL
cover only a case in one of its open-question categories, and every other semantic expectation
SHALL be a hand-checked value in the test source. A new test outside these areas that needs a database only
for input data SHALL use the in-memory test sources and read no native fixture.

#### Scenario: Suite membership is explicit
- **WHEN** a test class asserts native-captured expected values
- **THEN** it belongs to one named area of the permanent suite, and the end-to-end query set lists its queries

#### Scenario: Operator oracles are a named area
- **WHEN** the aggregate, distinct, order-by, recursive extend, path value, optional match, or subquery oracle tests of `processor/pipeline-runtime` assert native-captured results
- **THEN** they belong to the query execution oracle area

#### Scenario: Input-only data comes from in-memory sources
- **WHEN** a new unit or golden test class needs a database only to obtain input data
- **THEN** it builds that database from the in-memory test sources and reads no native fixture

## ADDED Requirements

### Requirement: Open-question categories of the semantic oracle area
The semantic oracle area SHALL admit native-captured assertions in exactly these categories: error text; null, NaN, signed-zero, and ID ordering; overflow and type-bound casts; input and value text; bit-exact floating results; hash values of native index probes; native defaults (estimates, plans, pass order); and native outcomes recorded beside a `beyond-native` divergence.

#### Scenario: Plain truth table is hand-checked
- **WHEN** a test asserts results that follow from the specification without a native question, such as the three-valued truth table of `AND` or `IS NULL` over ordinary values
- **THEN** its expected values are written in the test source, and the test reads no native fixture for them

#### Scenario: Native edge outcome stays captured
- **WHEN** a test asserts the result or error text of an operation at a type bound, at a NaN or signed zero, or on input text native accepts or rejects
- **THEN** it may read the native-captured expectation, and its exception entry names the matching category

#### Scenario: Native default guard stays captured
- **WHEN** a test pins a native default that the specification allows Ladybug4j to depart from, such as a cardinality estimate or a recorded native plan used as a no-worse-than-native guard
- **THEN** it may read the native capture under the native-default category, and a change that departs from the default updates the test in that change

### Requirement: Main module tests read native fixtures only for the compatibility suite or a storage reason
Classes in the test sources of `main` SHALL NOT read native fixture files, directly or through a shared test helper, except classes on a committed list. Each entry SHALL name either its permanent-suite area and the native fact it asserts, or a storage reason: real pages, the database or client API over a real file, an on-disk native index, or native decode inside a measured path. Data volume alone is not a storage reason. A check run by `check` SHALL enforce this.

#### Scenario: New main test reads a native fixture
- **WHEN** a `main` test class references a file under the native fixture tree, or calls a test helper that opens one, and is not on the list
- **THEN** `check` fails and names the class and the fixture path or helper

#### Scenario: Listed main reader names its area or reason
- **WHEN** the check runs on the committed tree
- **THEN** it reports each listed `main` class with its area or storage reason, fails on an entry that names neither a permanent-suite area nor a storage reason, and fails if a listed class no longer reads a native fixture

#### Scenario: Helper reach is visible
- **WHEN** a shared `main` test helper offers both native-fixture access and fixture-free utilities
- **THEN** the native-fixture access is reachable only through names the check recognizes, so a class that uses only the fixture-free utilities is not counted as a reader

#### Scenario: Volume comes from in-memory sources
- **WHEN** a `main` test needs many rows or edges only to reach a size-dependent behaviour, such as the adaptive switch to generated stages, and asserts no page, file, or native-index fact
- **THEN** it builds that volume from the in-memory test sources and is not on the list
