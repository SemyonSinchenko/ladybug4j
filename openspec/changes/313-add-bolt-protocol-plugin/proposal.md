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
