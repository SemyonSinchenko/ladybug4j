# Tasks

## 1. Core API

- [x] 1.1 `api.Connection.start(PreparedStatement, QueryParameters)`: start an execution without waiting for its first unit
- [x] 1.2 `api.QueryResult.isExhausted()`: a non-blocking end probe
- [x] 1.3 `ClientException.causeCode()` filled from the cause chain (value overflow, conversion, runtime, unsupported)
- [x] 1.4 Tests for 1.1-1.3 in `DatabaseApiTest`

## 2. The `:bolt` subproject

- [x] 2.1 Subproject, module descriptor, lockfile, BOM entry, support entries and architecture-map rows
- [x] 2.2 PackStream writer and bounded reader
- [x] 2.3 `bolt` result format: framed `RECORD`s from vector views, plan-time column check
- [x] 2.4 Value mapping for every supported logical type, graph values, legacy and element ids
- [x] 2.5 `BoltConnection`: handshake 5.0-5.4, authentication, `RUN`/`PULL`/`DISCARD`, transactions, `RESET`, `ROUTE`, failures, cleanup
- [x] 2.6 Parameters onto `QueryParameters`; map parameters fail (draft 352)
- [x] 2.7 Connect-time statements answered from the catalog
- [x] 2.8 Neo4j status-code table

## 3. Tests

- [x] 3.1 PackStream round trips, framing and hostile input (`PackStreamTest`)
- [x] 3.2 Scripted sessions over the `benchmark-small` fixture (`BoltConnectionTest`)
- [x] 3.3 Per-row allocation budget and hot-method bytecode budget (`BoltHotPathTest`)

## 4. Delivery

- [x] 4.1 Drafts 352 (map parameters) and 353 (Bolt 4.4 and 5.5+)
- [x] 4.2 Regenerate `support-matrix.json` and `build-manifest.json`
- [x] 4.3 `checkFormat`, `check`, `slowCheck`
