# Proposal

Draft stub from the Arrow Flight request after change 315 (2026-12-26). Unplaced. Depends on draft
358 (IPC encoding).

## Why

Arrow has no query standard of its own, but Arrow Flight SQL is the de-facto columnar
client-server protocol. ADBC's Flight SQL driver (`adbc_driver_flightsql`, also in Go, C and Java)
gives Python, R and others an Arrow-native client without a driver of our own. The Bolt drivers
decode rows into objects: the Neo4j Python driver took 20-23 s for a 2M-row result that the
in-process export returns in 6 ms (measurement in draft 358).

LadybugDB's own Flight server shows the native convention: `LadybugDB/ladybug-adbc-python`,
`ladybug_flight_server.py`, read on 2026-12-26 at its single commit. It is a separate project; the
`v0.22.1` engine has no server, and its `docs/partitioning.md` mentions ADBC/Flight only as a
future client for remote partitions. That server:
- serves `grpc://`, default port 50051, settings `FLIGHT_HOST`, `FLIGHT_PORT`, `LADYBUG_DB`, with
  no TLS and no auth;
- takes Cypher in the Flight SQL `query` field: `GetFlightInfo` accepts an Any-wrapped
  `CommandStatementQuery` or `CommandPreparedStatementQuery`, or a raw UTF-8 Cypher command
  descriptor, and returns one endpoint whose ticket is `TicketStatementQuery{statement_handle}`;
- streams the result from `DoGet` by handle, and treats an unknown ticket as Cypher text;
- answers `GetSchema`;
- implements the `CreatePreparedStatement` and `ClosePreparedStatement` actions, with a cache
  capped at 512 handles;
- has its own `show_tables`, `schema` and `list_queries` actions, which return `str(dict)` bytes;
- lists demo flights from `ListFlights`;
- has no `DoPut`, `DoExchange` or `ListActions`;
- is used from Python as `adbc_driver_flightsql.dbapi.connect("grpc://host:50051")`, then
  `cursor.execute(cypher)` and `fetch_arrow_table()`.

Matching that shape means clients written against native Ladybug's Flight server work unchanged.

## What Changes

- A `flight` plugin module, embeddable like `bolt`: a Flight SQL service over the public `main`
  API, hosted by the `server` beside Bolt.
- Transport: grpc-java with protobuf classes generated at build time from Apache Arrow's
  `Flight.proto` and `FlightSql.proto`.
  - The `.proto` files are pinned to an Arrow release, keep their license notice and provenance,
    and generation is reproducible.
  - Arrow Java Flight is not used. Its allocator would own result buffers, against the change 305
    rule that Arrow Java may wrap engine bytes but never owns them. It is also a much larger
    dependency closure.
  - A `FlightData` marshaller streams draft 358's per-unit header and body without building an
    Arrow Java `VectorSchemaRoot`.
  - The design records the closure size and the measured cost against an Arrow Java Flight
    prototype; the prototype must be a fair implementation if the comparison is used to reject.
- RPCs, compatible with the native server:
  - `GetFlightInfo` takes `CommandStatementQuery`, `CommandPreparedStatementQuery` or a raw UTF-8
    command. It prepares the query and checks the result schema without starting execution, then
    returns one endpoint and a ticket. Execution starts at `DoGet`, so an unfetched ticket holds no
    running query.
  - Tickets and handles carry an idle lifetime and a per-session cap.
  - `DoGet` streams the IPC result. An unknown ticket that is valid UTF-8 runs as Cypher, as in
    the native server.
  - `GetSchema` serves the result schema.
  - `DoAction` supports `CreatePreparedStatement` and `ClosePreparedStatement`.
  - Parameters bind through `DoPut` with `CommandPreparedStatementQuery`, one parameter row. The
    native server lacks this, but Flight SQL defines it.
  - `CancelFlightInfo` cancels a query, and a gRPC call cancel or a client disconnect cancels the
    running execution.
- Read-only engine:
  - `CommandStatementUpdate`, ingest and transactions fail with a stable diagnostic mapped to a
    gRPC status.
  - Engine errors map to gRPC codes with the `LBJ-…` diagnostic in the status details. An
    admission rejection maps to `RESOURCE_EXHAUSTED`.
- Metadata RPCs:
  - Find out which RPCs `adbc_driver_flightsql` issues for connect, execute, prepared execute,
    `adbc_get_info`, `adbc_get_objects` and `adbc_get_table_schema`.
  - Implement `CommandGetSqlInfo` and the catalog commands those calls need, from the catalog's
    node and rel tables. Everything else answers `UNIMPLEMENTED`.
- Native-specific actions:
  - Decide `show_tables`, `schema` and `list_queries` with the maintainer: keep them for
    compatibility (with JSON bodies, not `str(dict)`), or leave them out.
  - Demo flights are not served.
- Security:
  - Optional TLS through the server's SSL bundles.
  - Auth through the server's users: Flight SQL basic auth on the handshake or header, answered
    with a bearer token whose lifetime is bounded, constant-time checks. An auth mode of `none`
    is allowed.
- Server settings `ladybug4j.flight.*`: enabled, host, port (default 50051, as native), connection
  and ticket limits, idle timeout, SSL bundle. Health details and metrics as for Bolt.
- Tests:
  - The ADBC Flight SQL driver from Python covers types, parameters, errors, cancellation and auth.
  - A grpc-java client covers ticket lifetime, disconnect cancellation and leak checks.
- Measurement on the maintainer's hosts, against in-process Arrow and the Bolt server on the
  queries of draft 358, with the scope named. The gate is no unexplained serial bottleneck in the
  server.

## Capabilities

### New Capabilities
- `flight/flight-sql`: the Flight SQL service.

### Modified Capabilities
- `server/bolt-server`: the server hosts the Flight endpoint, its settings, health and metrics.
- `project/build`: the module, generated protobuf sources, the dependency list.

## Impact

New `flight` module; `server`; new pinned dependencies (grpc-java, protobuf-java) in the server's
dependency list.
