# Proposal

Draft stub (2026-12-24, maintainer request: Bolt as the client protocol, because drivers exist in every major language
instead of a hand-made Arrow Flight with custom authorization); the maintainer places it in the order table.

Depends on: 200-add-result-sink-spi, 311-extend-result-format-spi, 014-add-public-api-and-jpms-modules, 312-admit-concurrent-sessions-under-one-memory-budget.

## Why

A Bolt endpoint makes the engine usable from existing Bolt drivers: Java, Python, JavaScript, .NET and Go, plus
community drivers. Memgraph shows a non-Neo4j engine behind Bolt works in production. The protocol logic and the
result encoding belong in a plugin. Sockets, TLS, authentication back-ends and connection management belong in the
server (314), so the plugin is transport-agnostic and testable without a network.

## What Changes

- **Result encoding.** A PackStream format sink on 200's SPI. It writes `RECORD` messages straight from execution
  vectors and the factorized expansion, never through Arrow result batches. A generated per-schema encoder kernel is
  allowed behind the visible sink operator, with no object per row. Encoded bytes are leased under `RESULT` and
  counted as a copy by their own reason.
- **Protocol state machine** over a byte channel the host provides: version handshake; `HELLO`/`LOGON` with an
  authentication callback (the server plugs in LDAP, OIDC and others); `RUN`, `PULL n`, `DISCARD`, `RESET`,
  `GOODBYE`; `BEGIN`/`COMMIT`/`ROLLBACK` as read-only stubs; chunked framing; `SUCCESS`/`FAILURE`/`IGNORED`
  metadata.
- **Mapping onto the engine:**
  - `PULL n` maps to the hand-off's park and resume.
  - `RESET`, `DISCARD` and disconnects map to stream cancel.
  - A failure after `RECORD`s ends the stream with a `FAILURE` that clients read correctly.
  - Engine errors map to Neo4j-style status codes, for example an unsupported feature to a client error.
- **Graph values:**
  - A `Node` carries its element id, labels and every property.
  - A `Relationship` carries start and end ids.
  - A `Path` carries its node and relationship sequences.
  - Temporal, duration and point structures are supported.
  - Element ids are stable strings with a snapshot or database identity.
  - The design checks what the binder projects for a bare node variable today, because Arrow may get a struct of
    selected columns.
- **Client compatibility:**
  - `bolt://` first. `ROUTE` returns a single-server routing table for `neo4j://`.
  - The server agent string is chosen on purpose.
  - Stubs answer from the catalog for the procedures that drivers and tools call on connect: `dbms.components()`,
    `SHOW DATABASES`, `db.labels()`, `db.relationshipTypes()`, `db.propertyKeys()`, `db.schema.visualization()`.
- **Licensing check:** the protocol documentation is public and the official drivers are Apache-2.0. The design
  records the provenance of the protocol facts it relies on.

## Non-goals

- Network transport, TLS, authentication back-ends, configuration (314).
- Writes.
- Neo4j-specific Cypher beyond the connect-time stubs. Unsupported queries fail with a proper `FAILURE`.

## Capabilities

### New Capabilities
- `bolt/protocol`, `bolt/packstream-sink` (names to be fixed in the design).

## Impact

New plugin subproject. Uses 200's sink SPI and the public session API. No new core dependency.

## Spike findings (2026-12-26)

A throwaway spike (overnight run 301-310) built a PackStream `ResultFormat` on change 200's SPI and a
single-threaded Bolt 5.4 loop over a socket, and drove it with the official Python driver
(`neo4j` 6.4.1) and a raw Bolt client against `fixtures/native-v49/databases/fixture-db-multi`.
Host: the maintainer's laptop in the dev container, CPU throttled near 1.1 GHz; numbers are
smoke-scope only and decide nothing.

What worked as-is:

- The driver negotiated 5.4 from a server that answers only 5.0-5.4, accepted `HELLO`/`LOGON`
  without checking the agent string (`Neo4j/5.26.0` and `Ladybug4j/0.1.0` both worked), sent
  `PULL {n: 1000}` by default and `DISCARD {n: -1}` when a session closed early, and used
  `BEGIN`/`COMMIT` as no-op stubs.
- `NODE`, `REL` and `RECURSIVE_REL` columns map directly onto Bolt `Node`, `Relationship` and
  `Path`. The binder projects a bare node variable as a struct of `_ID`, `_LABEL` and every
  property, a rel as `_SRC`, `_DST`, `_LABEL`, `_ID` and properties, and a path as `_NODES` and
  `_RELS` lists. Element ids as `"<tableId>:<offset>"` round-trip through the driver.
- The writer only sees expanded row blocks, and `PULL n` splits units at record boundaries; a unit
  keeps its records' end offsets. With 16-row units and `fetch_size=10` a 1,728-row cross product
  arrived complete and distinct. Eight concurrent sessions over one `Database` ran without errors.
- A failure after `RECORD`s (division by zero at row 50,000) reached the client as records then
  `FAILURE`, which the protocol allows.
- Encoding cost: 2,000,000 single-`INT64` rows took about 70 ms to encode warm in-process (heap
  buffers, one `RECORD` message per row), against about 65-100 ms for the Arrow path of the same
  query. End to end over the socket to a Python reader it took about 0.8-1.4 s, dominated by
  per-record framing writes and the client.

Hidden risks the design must answer:

1. **Cypher dialect, not the protocol, is the compatibility gap.** Through the driver:
   - `elementId`, `type`, `toInteger` and `toString` do not exist;
   - `labels`, `keys`, `properties` and `collect` are unimplemented built-ins
     (`LBJ-function-unsupported-builtin`);
   - map projection `n {.name}`, list comprehension with `WHERE`, `CALL db.labels()`,
     `CALL dbms.components()` and `SHOW DATABASES` do not parse;
   - `id(n)` returns the internal id as a value named `n._ID`, and `count(*)` is named
     `COUNT_STAR()`.

   Drivers work, but tools and OGMs that issue Neo4j Cypher do not. Draft `348-add-neo4j-cypher-compatibility` holds this.
2. **Blocking plans make `RUN` slow.** `Connection.query` returns only after a blocking plan
   (an aggregate) produced, so `RUN SUCCESS` arrived after the whole 2.2 s count. A `RESET`
   pipelined behind it was read only afterwards and cancelled nothing. The server (314) needs a
   reader that handles `RESET`, `GOODBYE` and disconnects while a `RUN` or `PULL` runs (calling
   `Connection.interrupt` or `QueryResult.cancel`). Alternatively the plugin answers `RUN` before
   production and reports `t_first` honestly.
3. **Answering `has_more` blocks.** After `PULL n` the plugin must know whether more records
   follow, which takes the next unit and waits for production. A slow tail delays the
   `SUCCESS {has_more}` of a page that is already complete.
4. **The plugin owns cleanup on socket failure.** A write failure mid-stream left the in-hand
   unit's 16 KB in `CLIENT_RESULTS` for good, because closing the `Connection` does not reclaim a
   result (results outlive connections by design). A parked result also keeps its execution's
   working memory: `UNWIND range(1, 50000000)` held about 400 MB while the client sat after
   `PULL 1`. The server needs idle timeouts and a per-connection close of the open result and
   unit.
5. **Encoding failures surface late.** A column type without a Bolt mapping (`DATE`, `TIMESTAMP`,
   `INTERVAL` in the spike) fails inside execution as `LBJ-processor-execution-failed`, after
   `RUN SUCCESS`. Arrow rejects unmappable types at prepare (`LBJ-main-arrow-export-type`). The
   format SPI needs a prepare-time column check (311).
6. **Error mapping must unwrap.** Engine failures during production arrive wrapped
   (`LBJ-processor-execution-failed` around `ExpressionEvaluationException`). Mapping them to Neo4j
   codes (for example an arithmetic error to a client error, not `DatabaseError`) needs the cause
   or a stable diagnostic id on the wrapper.
7. **Parameters.** Scalars and lists map onto `QueryParameters`. Map parameters have no
   `QueryParameters` form, and drivers send them often (for example `UNWIND $rows AS row`).
8. **Bolt 5.6+.** The driver synthesized GQL status `50N42` for every failure, because 5.4 has
   no GQL fields. Newer drivers and 5.6/5.7 servers expect `gql_status` and diagnostic records;
   choose the highest minor the plugin implements on purpose.
9. **Framing.** Each record is a separate chunked message, so per-record framing writes dominated
   the socket path. The encoder can write the chunk header into the unit, so the transport does
   one bulk write per unit slice.
10. **Legacy integer ids.** `Node.id` must be a 64-bit integer. The spike packed
    `tableId << 48 | offset`, which is only safe while offsets stay below 2^48. Deprecated
    integer ids need a stated mapping.

## Moved here from change 311 (2026-12-26)

Change 311 shipped the format's column check (`ResultFormat.check`) and left these to the first wire
format, which is this change:
- **Error identity.** Classify execution causes (expression and function value errors, overflow,
  unsupported features) so Bolt maps them to client or database status codes; today a writer or
  operator failure reaches `nextUnit` as `LBJ-processor-execution-failed` with the cause attached.
- **End of stream.** The consumer of units writes the trailer or the `FAILURE` record itself; add a
  format-level hook only if that proves insufficient.
- **Per-statement format choice**, only if a session needs two formats.
- **Per-row unit boundaries** stay plugin-side (an `int[]` of record ends per unit).

## Questions for the maintainer (2026-12-26)

Implementation stopped before code in the autonomous run of 2026-12-26 (305, 310-312 archived);
each question has a recommendation.

1. **Protocol versions.** Implement Bolt 5.0-5.4 only (what the spike proved with driver 6.4.1),
   or also 5.6/5.7 with `gql_status` and diagnostic records? Recommendation: 5.0-5.4 now, GQL
   status as a draft, because 5.4 drivers synthesize a status and 5.6+ needs a GQL code table.
2. **When `RUN` answers.** `Connection.query` returns after the first batch, so `RUN SUCCESS` of a
   blocking plan waits for the whole aggregate. Answer `RUN` after prepare (fields known) and start
   production behind it, or keep the spike's behaviour? Recommendation: after prepare; it needs a
   public way to start an execution without waiting for its first unit (a `QueryResult` that
   starts lazily or an `execute` variant), which this change would add.
3. **`has_more`.** Peek the next unit (blocks on a slow tail), or send `has_more: true` unless the
   end is already known and let a later `PULL` return zero records with `has_more: false`?
   Recommendation: the latter, with a non-blocking end probe on `QueryResult`.
4. **Error identity.** Neo4j codes need to tell client errors (syntax, semantic, arithmetic,
   argument, unsupported) from database errors. Recommendation: a stable cause code on
   `ClientException` for execution failures, taken from the original exception (expression and
   function value errors, aggregate overflow, unsupported features), with the Bolt plugin owning
   the Neo4j code table.
5. **Legacy integer ids.** Recommendation: `tableId << 48 | offset`, failing the record with a
   `FAILURE` if an offset reaches 2^48; element ids `"<tableId>:<offset>"`, valid for one
   database file version.
6. **Map parameters.** `QueryParameters` has no map form, and drivers send maps often
   (`UNWIND $rows AS row`). Add a struct/map parameter form in this change, or fail such `RUN`s
   with a client error and draft it? Recommendation: draft it; it is binder and public-API work.
7. **Connect-time procedures** (`dbms.components()`, `SHOW DATABASES`, `db.labels()` and the
   rest) do not parse today. Recommendation: the plugin answers a fixed list of exact statements
   from the catalog until draft 348 adds the dialect.
8. **Module.** Recommendation: a new subproject `:bolt` (module
   `io.github.semyonsinchenko.ladybug4j.bolt`), JDK only, on the public API and
   `processor.spi`, outside the fat jar like `:s3`, with a transport-free protocol core driven by
   tests and a loopback socket only in tests; the server (314) owns real sockets.

## Maintainer decisions (2026-12-26)

1. Bolt 4.4 and 5.x are the target; 5.0-5.4 is enough for this change. Bolt 4.4 and 5.5+ (GQL
   status) are draft 353.
2. `RUN` answers after prepare; the public API gains a way to start an execution without waiting for
   its first unit.
3. `has_more: true` unless the end is already known, with a non-blocking end probe on
   `QueryResult`.
4. A stable cause code on `ClientException`; the plugin owns the Neo4j code table.
5. Legacy ids `tableId << 48 | offset` (a `FAILURE` at 2^48), element ids `"<tableId>:<offset>"`.
6. Map parameters: draft 352.
7. The plugin answers a fixed list of connect-time statements from the catalog until draft 348.
8. A new subproject `:bolt`.
