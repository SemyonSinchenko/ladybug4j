# Design

## Context

Change 200 gave the engine a result-format SPI and change 311 a plan-time column check on it.
The spike of 2026-12-26 (see the proposal) showed that Bolt drivers work against a PackStream
format on that SPI and listed ten risks. The maintainer answered the open questions on
2026-12-26 (proposal, "Maintainer decisions"). This change ships the plugin itself; the network
server, TLS and authentication back-ends are change 314.

## Decisions

### Module and dependencies

A new subproject `:bolt` (module `io.github.semyonsinchenko.ladybug4j.bolt`). It depends on
`main` (the public `api` package), on `processor.spi` for the format SPI, and on `common` for
the vector views and support registry. It uses nothing beyond the JDK. No engine module depends on
it, the distributable jar does not carry it, and it is published with the other modules and
pinned in the BOM. Its support entries live in `MainContracts` under area `bolt`, like the Arrow
adapter's, because the plugin depends on `main`. `main` exports its `main` package to `bolt` for
the build version, and `common.support` is exported to `bolt` for the unsupported-feature
diagnostic.

The protocol core is transport-free: `BoltConnection.serve(InputStream, OutputStream)` runs one
session on streams the host provides. Tests drive it over in-memory streams; change 314 puts it
behind sockets.

### Result encoding: the `bolt` format

`BoltResultFormat` (`bolt`) writes complete, framed `RECORD` messages from the engine's
`VectorView`s into one reused per-writer buffer, never through Arrow batches. Each record carries
its two-byte chunk header and its `00 00` end marker, so the transport writes a unit's records with
one bulk `write` per record range (spike risk 9); a record beyond 65,535 bytes is split into chunks
in place. A unit closes at 1,024 records or 64 KiB. `take` copies the bytes once into a unit
leased under the result's `RESULT` pool for the bytes plus four bytes per record end offset, and
reports them as the writer's copied bytes. Encoding allocates no object per row: strings are
written from the vector's UTF-8 bytes, element ids and UUIDs through a per-writer scratch array
(allocation-budget test `BoltHotPathTest`). A generated per-schema encoder kernel was not built:
the plain encoder is not the measured bottleneck (spike: about 70 ms warm for 2,000,000 rows,
comparable to the Arrow path); draft 351 measures encodings first.

`check` (change 311) rejects, before the statement runs, columns with no Bolt value:
`UINT64`, `INT128`, `UINT128` (values outside a Bolt Integer), `DECIMAL` (no exact Bolt form),
`ANY` and `POINTER`, and maps whose keys are not strings, at any nesting depth. It throws
`UnsupportedFeatureException` with `LBJ-bolt-column-type`, which becomes
`Neo.ClientError.Statement.UnsupportedOperationError` (spike risk 5).

Value mapping:

| Engine type | Bolt value |
| --- | --- |
| `BOOL` | Boolean |
| signed integers, `UINT8`-`UINT32`, `SERIAL` | Integer |
| `FLOAT`, `DOUBLE` | Float |
| `STRING`, `JSON` | String |
| `BLOB` | Bytes |
| `UUID` | String, lower-case hyphenated |
| `INTERNAL_ID` | String `"<tableId>:<offset>"` |
| `DATE` | Date `44` (days) |
| `TIMESTAMP`, `_SEC`, `_MS`, `_NS` | LocalDateTime `64` (seconds, nanoseconds) |
| `TIMESTAMP_TZ` | DateTime `49` (UTC seconds, nanoseconds, offset 0) |
| `INTERVAL` | Duration `45` (months, days, seconds, nanoseconds) |
| `LIST`, `ARRAY` | List |
| `MAP` (string keys) | Dictionary |
| `STRUCT` | Dictionary of its fields |
| `UNION` | the value of its active member |
| `NODE` | Node `4E` (id, labels, properties, element id) |
| `REL` | Relationship `52` (8 fields) |
| `RECURSIVE_REL` | Path `50` when its node and relationship counts fit; otherwise a List of Relationships |

The binder projects a node as a struct of `_ID`, `_LABEL` and every property, a relationship as
`_SRC`, `_DST`, `_LABEL`, `_ID` and properties, and a path as `_NODES` and `_RELS` (spike). The
encoder reads those fields by name once, at shape-building time, and writes the remaining fields as
properties; a null property is left out, as Neo4j does.

Identifiers (maintainer decision 5): the legacy integer id is `tableId << 48 | offset`; an offset
at or beyond 2^48 (or a table id at or beyond 2^15) fails the execution, and so the `PULL`, with
`LBJ-bolt-column-type`, sent as `Neo.ClientError.Statement.UnsupportedOperationError`. The element
id is `"<tableId>:<offset>"`, valid for one database file version. A path's relationship indices
are 1-based and negative when the relationship runs against the path's direction; node indices are
0-based and the first node is implied.

### Starting an execution without waiting (maintainer decision 2)

`Connection.query` and `execute` return after the first unit, so a blocking plan delays `RUN
SUCCESS` until production ends (spike risk 2). `api.Connection.start(PreparedStatement,
QueryParameters)` starts the execution and returns at once; the first `nextUnit` waits as usual.
`RUN` therefore answers with its fields right after prepare and start, and `t_first` is the time
to that point.

### `has_more` without blocking (maintainer decision 3)

`api.QueryResult.isExhausted()` answers, without waiting, whether production ended successfully
and every unit was taken. `PULL n` sends `has_more: true` when it stopped at `n` records unless
the records in hand are used up and `isExhausted()` is true. A later `PULL` may then find no
records and answer `has_more: false` with the summary. A slow tail never delays a complete page
(spike risk 3).

### Error identity (maintainer decision 4)

`ClientException` gains `causeCode()`: for an execution failure the stable class of its original
cause, otherwise the error code itself. The client facade fills it from the cause chain:
`LBJ-client-value-overflow` (aggregate overflow, or a function value error of kind overflow),
`LBJ-client-value-conversion`, `LBJ-client-value-runtime`, `LBJ-client-unsupported` (an
`UnsupportedFeatureException` anywhere in the chain); otherwise the engine's diagnostic id
(spike risk 6). The plugin owns the Neo4j table (`BoltErrors`):

| Cause or code | Neo4j status code |
| --- | --- |
| `LBJ-client-unsupported` | `Neo.ClientError.Statement.UnsupportedOperationError` |
| `LBJ-client-value-overflow`, `-value-runtime` | `Neo.ClientError.Statement.ArithmeticError` |
| `LBJ-client-value-conversion`, invalid argument | `Neo.ClientError.Statement.ArgumentError` |
| parser error | `Neo.ClientError.Statement.SyntaxError` |
| binder error | `Neo.ClientError.Statement.SemanticError` |
| execution cancelled | `Neo.ClientError.Transaction.Terminated` |
| execution timeout | `Neo.ClientError.Transaction.TransactionTimedOut` |
| memory limit | `Neo.TransientError.General.TransactionMemoryLimit` |
| admission timeout | `Neo.TransientError.Statement.ExecutionTimeout` |
| execution failed | `Neo.DatabaseError.Statement.ExecutionFailed` |
| anything else | `Neo.DatabaseError.General.UnknownError` |
| failed authentication | `Neo.ClientError.Security.Unauthorized` |
| protocol violation | `Neo.ClientError.Request.Invalid` |

### Protocol (Bolt 5.0-5.4, maintainer decision 1)

- **Handshake.** The magic `60 60 B0 17`, then four proposals `[reserved, range, minor, major]`.
  The session picks the first proposal whose major is 5 and whose range covers a minor at or below
  4, answering the highest such minor; otherwise it answers zero and ends. Bolt 4.4 and 5.5+ are
  draft 353.
- **Authentication.** 5.0 carries the token in `HELLO`; 5.1+ in `LOGON`, with `LOGOFF` returning
  to the authentication state. The host's `BoltAuthenticator` decides. A refused token sends
  `Neo.ClientError.Security.Unauthorized` and ends the session. `HELLO SUCCESS` carries `server`
  `Ladybug4j/<version>`, a `connection_id` `bolt-<n>` and empty `hints`.
- **Messages.** `RUN` (prepare, start, `SUCCESS {fields, t_first}` plus `qid` in a transaction),
  `PULL {n}` and `DISCARD {n}` with `n > 0` or `-1`, `BEGIN`/`COMMIT`/`ROLLBACK` as no-ops grouping
  read-only statements, `RESET` (cancels and closes the open result, leaves any failure),
  `GOODBYE`, `TELEMETRY` (accepted and ignored), `ROUTE` (one address for the `ROUTE`, `READ` and
  `WRITE` roles: the client's own `address` routing context, else `localhost:7687`, with a 300 s
  ttl and database `neo4j`). The summary after the last record is `{type: "r", t_last, db:
  "neo4j"}`.
- **Failures.** After a `FAILURE` every message except `RESET` and `GOODBYE` is answered with
  `IGNORED`. A failure after records is sent as a `FAILURE` after the `RECORD`s. A malformed or
  unknown message, a message beyond 16 MiB or a message in the wrong state is a protocol
  violation: `Neo.ClientError.Request.Invalid`, then the session ends.
- **Cleanup (spike risk 4).** When `serve` returns or throws, and on `close()`, the session
  cancels and closes the open result, the unit in hand and its connection. `interrupt()` may come
  from another thread (a host that sees a disconnect or a pipelined `RESET` while a `PULL` waits).
  Idle timeouts belong to the server (314).

### Parameters (maintainer decision 6)

`RUN` parameters map onto `QueryParameters`: Boolean, Integer, Float, String, Bytes, null, the
temporal structures Date, LocalDateTime, DateTime and Duration, and lists (nested or not) of
booleans, integers, floats, strings and nulls. A Dictionary parameter, a list holding another
value, or another structure fails the `RUN` with
`Neo.ClientError.Statement.UnsupportedOperationError`; map parameters are draft 352.

### Connect-time statements (maintainer decision 7)

The plugin answers these exact statements itself (case, repeated whitespace and trailing
semicolons ignored), from the catalog through the engine's own table functions: `CALL
dbms.components()` (and its two common `YIELD` forms), `SHOW DATABASES`, `SHOW DATABASE neo4j`,
`SHOW DEFAULT DATABASE`, `SHOW HOME DATABASE`, `CALL db.labels()`, `CALL db.relationshipTypes()`,
`CALL db.propertyKeys()` and `CALL db.schema.visualization()`. Every other statement goes to the
engine. Draft 348 replaces the list with dialect support.

## Protocol fact provenance

The message tags, structure layouts, handshake format, metadata keys and status codes come from
the public Neo4j Bolt protocol documentation
(`https://neo4j.com/docs/bolt/current/bolt/`, `.../bolt/message/`,
`.../bolt/structure-semantics/`, `https://neo4j.com/docs/bolt/current/packstream/`) and the
public status-code list (`https://neo4j.com/docs/status-codes/current/`), read on 2026-12-26. No
driver or server source code was copied. The official drivers used to validate the spike are
Apache-2.0.

## Risks

- Tools that send Neo4j Cypher still fail on the dialect (draft 348).
- A single-threaded `serve` reads a pipelined `RESET` only after the current message; the host
  calls `interrupt()` (314).
- The `t_first`/`t_last` values are milliseconds of this process, not of a server.
