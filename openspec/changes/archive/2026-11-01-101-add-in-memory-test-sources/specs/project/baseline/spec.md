# Spec Delta

## ADDED Requirements

### Requirement: In-memory test sources
The repository SHALL provide test-only in-memory node and relationship table sources whose catalog entries are built in code, whose node columns are built from Java values with nulls, and whose adjacency is built from edge lists. Consumers SHALL reach them through the same table, scan, adjacency, and primary-key contracts that native-backed tables serve. They SHALL never write native-format bytes.

#### Scenario: Unit test states its data inline
- **WHEN** a unit test declares a node table with typed properties and a primary key, a few rows with nulls, a relationship table between two node tables, and its edges as source/destination pairs with properties
- **THEN** the test obtains a catalog snapshot and opened tables over that data without opening or creating any file that holds database content

#### Scenario: Same operators run over both sources
- **WHEN** a physical plan with a node scan, an extend, and a primary-key lookup is mapped and executed over in-memory tables
- **THEN** the plan uses the same scan, extend, and lookup operators that execute over native-backed tables, and no operator branches on which source it reads

#### Scenario: Sources stay off the production classpath
- **WHEN** the distributable jar and the runtime classpath of every subproject are inspected
- **THEN** neither contains an in-memory test source class

### Requirement: In-memory source build validation
Building an in-memory source SHALL fail deterministically, before any table is published, on input that a native database cannot hold: a property type the native read path does not support, a column whose row count differs from its table, a null or duplicate primary key, a value that does not fit its declared type, or an edge whose endpoint is not a row of the declared node table.

#### Scenario: Unsupported property type
- **WHEN** a test declares a property of a type that the native node scan does not decode
- **THEN** the build fails with a message naming the table, the property, and the type

#### Scenario: Dangling edge
- **WHEN** an edge names a destination offset beyond the destination node table's rows, or a deleted destination row
- **THEN** the build fails with a message naming the relationship table and the edge's position in its list

#### Scenario: Duplicate primary key
- **WHEN** two rows of a node table carry the same primary-key value, or one carries a null primary key
- **THEN** the build fails with a message naming the table and both row offsets, or the null row's offset

### Requirement: In-memory node scan conformance
For the same logical rows, an in-memory node table SHALL produce the same scan output as the native node table: vector layouts, rows per output batch, internal IDs, values, validity, string bytes, and the offsets skipped for deleted rows and semi-masked rows. Pushed column predicates MAY prune nothing.

#### Scenario: Node scan matches native scan of the same data
- **WHEN** the compatibility test builds an in-memory table from the native-captured rows of a committed node-scan fixture, including nulls, strings, dates, booleans, a tail batch, and deleted rows, and scans both tables with the same projected columns, ranges, and semi mask
- **THEN** every output batch of the in-memory scan equals the native batch in row count, internal IDs, values, validity bits, and string bytes

#### Scenario: Pushed predicate without pruning
- **WHEN** a node scan over an in-memory table receives pushed column predicates
- **THEN** it returns every visible, unmasked row of the range, and a filter applying the same predicates above the scan yields the same rows as over the native table

### Requirement: In-memory adjacency conformance
For the same logical edges, an in-memory relationship table SHALL produce the same extend output as the native relationship table in every stored direction: neighbor IDs, relationship IDs, properties, served parent positions, prefix offsets, rows per output batch, and the end-of-input signal. Degree and count helpers SHALL return the native values, and deleted edges SHALL be skipped as natively.

#### Scenario: Extend matches native adjacency of the same data
- **WHEN** the compatibility test builds an in-memory relationship table from the native-captured adjacency lists and relationship IDs of a committed CSR fixture with deleted edges and both stored directions, and extends both tables from the same bound batches
- **THEN** every output batch of the in-memory extend equals the native batch, and degree and count queries return equal values for every bound node

#### Scenario: Direction not stored
- **WHEN** an extend requests a direction that the relationship table's catalog entry does not store
- **THEN** the in-memory table fails with the same unsupported-feature diagnostic as the native table

### Requirement: In-memory primary-key lookup conformance
An in-memory node table with a primary key SHALL answer primary-key lookups with the visible row offset, or no row for a miss or a deleted row, as the native table does, and SHALL disclose its index access mode honestly as an index built in this process. A table declared without a primary-key index SHALL disclose that lookups fall back to a scan.

#### Scenario: Lookups match native lookups
- **WHEN** the compatibility test looks up every primary key of the node-scan fixture, keys absent from it, and keys of deleted rows in both the native and the in-memory table
- **THEN** both tables return the same offset or the same miss for every key

#### Scenario: Access mode is disclosed
- **WHEN** a plan over an in-memory table uses its primary-key index
- **THEN** the index descriptor reports an index rebuilt in this process, never a native index

### Requirement: Catalog entries built in code
A catalog built in code for a schema SHALL equal, in every field the binder, planner, and storage read, the catalog that native Ladybug writes for the same DDL: table IDs, property IDs, column IDs, logical types, primary key, relationship endpoints, multiplicities, and stored directions.

#### Scenario: Built catalog matches native catalog
- **WHEN** the compatibility test builds in code the schema of a committed node-scan fixture and a committed CSR fixture and reads the native catalog of each fixture
- **THEN** the entries agree on table and property names, table IDs, property and column IDs, logical types, primary keys, relationship endpoints, multiplicities, and stored directions

### Requirement: Exact planner statistics for in-memory sources
Tests SHALL be able to derive planner statistics from in-memory tables: exact row counts, exact distinct counts and value ranges per column, and exact per-direction relationship counts, active bound nodes, and maximum degree. The optimizer SHALL receive them as measured statistics, never as heuristic defaults.

#### Scenario: Statistics are exact
- **WHEN** statistics are derived for an in-memory table with 5 rows, 3 distinct non-null values in a column, and a relationship whose largest adjacency list has 4 edges
- **THEN** the statistics report 5 rows, 3 distinct values, and a maximum degree of 4, and none of them is marked heuristic

### Requirement: In-memory scans meet the steady-state allocation budget
Steady-state batches of an in-memory node scan or extend SHALL allocate no Java object per row, value, or edge, so that allocation-budget tests of operators running over in-memory sources measure the operator and not the source.

#### Scenario: Scan allocation is per batch only
- **WHEN** an allocation test drains a warmed in-memory node scan and an in-memory extend over several full batches and measures per-thread allocated bytes
- **THEN** the allocated bytes stay within the steady-state batch budget and do not grow with the number of rows or edges

### Requirement: Semantic module tests read no native fixtures
Classes in the test and test-fixture sources of the binder, planner, optimizer, expression, function, codegen, and processor subprojects SHALL NOT read native fixture files, except classes on a committed exception list where each entry states what native fact the class needs. A check run by `check` SHALL enforce this.

#### Scenario: New semantic test reads a native fixture
- **WHEN** a test or test-fixture class in one of those subprojects references a file under the native fixture tree and is not on the exception list
- **THEN** `check` fails and names the class and the fixture path

#### Scenario: Exception list is explicit
- **WHEN** the check runs on the committed tree
- **THEN** it reports each excepted class with its stated reason, and fails if an excepted class no longer references a native fixture
