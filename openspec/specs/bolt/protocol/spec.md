# protocol Specification

## Purpose

The optional Bolt plugin: a result format that encodes rows as Bolt records and a transport-free Bolt 5.0-5.4 session that serves a database to Bolt drivers over streams a host provides.

## Requirements

### Requirement: Bolt plugin module
The Bolt protocol SHALL live in the optional subproject `bolt` (module `io.github.semyonsinchenko.ladybug4j.bolt`), which depends only on `main`, `processor`, `common` and the JDK. No engine module SHALL depend on it, and the distributable jar SHALL NOT carry it. It SHALL register its result format through the platform service loader and offer it for explicit registration. Its protocol core SHALL run one session over an input and an output stream the host provides and SHALL open no socket.

#### Scenario: A session runs over in-memory streams
- **WHEN** a test writes a whole Bolt client conversation into a byte array and serves it with a database that registers the `bolt` format
- **THEN** the session answers every message in order into the output stream, without any network

### Requirement: Bolt result format
The `bolt` result format SHALL write each result row as one complete, chunk-framed Bolt `RECORD` message, encoded straight from the engine's column views with no Java object per row, into units of at most 1,024 records that close once their bytes reach 64 KiB, each unit holding the end offset of every record. A unit's bytes SHALL be leased from the result's memory and counted as copied bytes. Before the statement runs, the format SHALL reject a column of type `DECIMAL`, `ANY` or `POINTER`, or a map whose keys are not strings, at any nesting depth, with `LBJ-bolt-column-type`. `UINT64`, `INT128` and `UINT128` values SHALL be Bolt Integers value by value; a value outside the signed 64-bit range SHALL fail the stream with `LBJ-bolt-column-type` naming its column and the value in decimal.

#### Scenario: Rows arrive as Bolt values
- **WHEN** a query returns a node, a relationship, a one-hop path and a `DATE` from the `benchmark-small` fixture through a Bolt session
- **THEN** the record holds a `Node` with its labels, its properties and an element id `"<tableId>:<offset>"` that matches its integer id `tableId << 48 | offset`, a `Relationship` of eight fields whose start id is that node's, a `Path` of two nodes, one unbound relationship and indices `[1, 1]`, and a `Date`

#### Scenario: Unencodable columns fail before the query runs
- **WHEN** a Bolt `RUN` returns a `DECIMAL` column
- **THEN** the `RUN` is answered by a `FAILURE` with `Neo.ClientError.Statement.UnsupportedOperationError` and no record is produced

#### Scenario: Wide integers while they fit
- **WHEN** a Bolt session pulls `sum` over `[1, 2, 3]` (an `INT128`), a `UINT64` 7, an `INT128` -5 and a `UINT128` 9, and then `CAST(9223372036854775807 AS INT128) + 1 AS big`
- **THEN** the first record holds the Integers 6, 7, -5 and 9, and the second pull is answered by a `FAILURE` with `Neo.ClientError.Statement.UnsupportedOperationError` whose message names column `big` and the value 9223372036854775808

#### Scenario: Encoding allocates nothing per row
- **WHEN** rows of `INT64`, `STRING`, `INTERNAL_ID` and `DATE` columns are encoded repeatedly after warm-up
- **THEN** the encoder allocates no heap bytes per round beyond the allocation helper's tolerance, and no encoder method exceeds 1,000 bytes of bytecode

### Requirement: Bolt session protocol
A Bolt session SHALL accept the handshake magic and four version proposals and SHALL answer the highest Bolt 5 minor version at or below 4 that a proposal's range covers, or zero and end the session. The `HELLO` answer SHALL name the server agent `Neo4j/5.26.0 compatible graph database server - Ladybug4j/<version>`, because the official Java driver refuses an agent that does not start with `Neo4j/`. Bolt 5.0 SHALL authenticate in `HELLO`, Bolt 5.1 and later in `LOGON`, through the host's authenticator; a refused token SHALL be answered with `Neo.ClientError.Security.Unauthorized` and end the session. The session SHALL answer `RUN` once the statement is prepared and its execution started, with its field names, before the first record exists. `PULL n` SHALL send at most `n` records (all for `-1`) and SHALL report `has_more: false`, with the summary `type`, `t_last` and `db`, only when the end of the result is known without waiting; otherwise it SHALL report `has_more: true`. `DISCARD` SHALL skip records the same way. `BEGIN`, `COMMIT` and `ROLLBACK` SHALL group read-only statements without effect, and a `RUN` inside them SHALL report a `qid`. `ROUTE` SHALL return one address for the `ROUTE`, `READ` and `WRITE` roles. After a `FAILURE` every message except `RESET` and `GOODBYE` SHALL be answered with `IGNORED`, and `RESET` SHALL cancel and close any open result and return the session to ready. A malformed, unknown, oversized or out-of-state message SHALL be answered with `Neo.ClientError.Request.Invalid` and end the session. When the session ends for any reason, it SHALL cancel and close its open result, the unit in hand and its connection.

#### Scenario: Version negotiation
- **WHEN** a client proposes 5.8 with a range of 8, or 5.2 alone, or only 4.4 and 3.0
- **THEN** the session answers 5.4, 5.2, or zero and ends

#### Scenario: Paging with has_more
- **WHEN** a client runs a five-row query, pulls 2 and then pulls -1
- **THEN** it receives the fields, two records and `has_more: true`, then three records and a summary with `type` `r` and no `has_more`

#### Scenario: Failures and reset
- **WHEN** a statement fails to parse, the client pulls, resets, and runs a valid statement
- **THEN** the failure carries `Neo.ClientError.Statement.SyntaxError`, the pull is `IGNORED`, the reset succeeds and the valid statement returns its record

#### Scenario: A session that ends inside a result releases it
- **WHEN** a client pulls one record of a large result and the input ends
- **THEN** the session closes the result and its connection, and the next session runs normally

#### Scenario: The official Java driver accepts the server
- **WHEN** the official Neo4j Java driver verifies connectivity to a Bolt session
- **THEN** the session's agent starts with `Neo4j/` and names `Ladybug4j/` with the build version, and the driver proceeds to authenticate

### Requirement: Bolt status codes
Engine failures SHALL map to Neo4j status codes by the client error's cause code first and its error code second: unsupported features to `Neo.ClientError.Statement.UnsupportedOperationError`; value overflow and runtime value errors to `Neo.ClientError.Statement.ArithmeticError`; value conversion errors and invalid arguments to `Neo.ClientError.Statement.ArgumentError`; parser errors to `Neo.ClientError.Statement.SyntaxError`; binder errors to `Neo.ClientError.Statement.SemanticError`; cancellation to `Neo.ClientError.Transaction.Terminated`; execution timeouts to `Neo.ClientError.Transaction.TransactionTimedOut`; the memory limit to `Neo.TransientError.General.TransactionMemoryLimit`; the admission timeout to `Neo.TransientError.Statement.ExecutionTimeout`; a full admission queue to `Neo.TransientError.Request.NoThreadsAvailable`; other execution failures to `Neo.DatabaseError.Statement.ExecutionFailed`; and anything else to `Neo.DatabaseError.General.UnknownError`.

#### Scenario: Client and database errors are told apart
- **WHEN** a statement names an unknown label, and another statement passes a map parameter
- **THEN** the first fails with `Neo.ClientError.Statement.SemanticError` and the second with `Neo.ClientError.Statement.UnsupportedOperationError`

#### Scenario: A full admission queue is a transient error
- **WHEN** a statement fails with `LBJ-processor-admission-rejected`
- **THEN** the session's `FAILURE` carries `Neo.TransientError.Request.NoThreadsAvailable`, which drivers treat as retryable

### Requirement: Bolt parameters and connect-time statements
`RUN` parameters SHALL map onto query parameters: booleans, integers, floats, strings, bytes, nulls, the `Date`, `LocalDateTime`, `DateTime` and `Duration` structures, and lists, nested or not, of booleans, integers, floats, strings and nulls. Any other parameter SHALL fail the `RUN` with `Neo.ClientError.Statement.UnsupportedOperationError`. The plugin SHALL answer these exact statements itself, ignoring case, repeated whitespace and trailing semicolons, from the catalog: `CALL dbms.components()` and its two `YIELD name, versions, edition` forms, `SHOW DATABASES`, `SHOW DATABASE neo4j`, `SHOW DEFAULT DATABASE`, `SHOW HOME DATABASE`, `CALL db.labels()`, `CALL db.relationshipTypes()`, `CALL db.propertyKeys()` and `CALL db.schema.visualization()`. Every other statement SHALL go to the engine.

#### Scenario: List parameters and catalog answers
- **WHEN** a client runs `MATCH (p:Person) WHERE p.ID IN $ids RETURN p.ID ORDER BY p.ID` with a list of two ids inside a transaction, then `CALL db.labels();` and `call  dbms.components()`
- **THEN** the first returns the two persons with `qid` 0, the second returns every node table name of the fixture, and the third returns `Ladybug4j` with the build version
