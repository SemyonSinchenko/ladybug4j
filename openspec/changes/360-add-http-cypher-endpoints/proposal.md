# Proposal

Draft stub from the Arrow Flight request after change 315 (2026-12-26). Unplaced. The Arrow
response form depends on draft 358.

## Why

Native Ladybug's HTTP server is `LadybugDB/api-server`, a fork of `kuzudb/api-server`. Ladybug's
docs point to it for multi-process use (`docs.ladybugdb.com/concurrency`). Its README, read on
2026-12-26, describes:
- port 8000;
- settings `LBUG_FILE`, `MODE` (`READ_WRITE` or `READ_ONLY`), `LBUG_BUFFER_POOL_SIZE` and
  `CROSS_ORIGIN`;
- no auth;
- `GET /`, which returns `{"status": "ok", "version": ..., "mode": ...}`;
- `GET /schema`, which returns `nodeTables`, `relTables`, `relGroups` and `rdf`; each table has
  `name`, `comment` and `properties` (`name`, `type`, `isPrimaryKey`), and rel tables add `src` and
  `dst`;
- `POST /cypher`, which takes `{"query", "params"}` and returns `rows`, `dataTypes` and
  `isSchemaChanged`; nodes in rows carry `_label` and `_id: {offset, table}`.

Tools built for that API, including Ladybug Explorer if it uses it (to verify), could then talk to
the Ladybug4j server. An Arrow IPC response on the same route is the simplest columnar remote
path: plain HTTP, read with `pyarrow.ipc.open_stream`, no gRPC.

## What Changes

- On the server's existing HTTP port, the three routes with the native request and response shapes:
  - `mode` is always `READ_ONLY`.
  - `isSchemaChanged` is always `false`.
  - Write queries fail with the engine's read-only diagnostic.
  - The JSON value mapping follows the native server: verify it against the api-server source at a
    pinned commit and record it in a spec, including nodes, rels, paths, temporal values, decimals
    and large integers.
- `POST /cypher` with `Accept: application/vnd.apache.arrow.stream` streams the result as an Arrow
  IPC stream (draft 358), with the error status before the first byte where possible. A failure
  after the first byte closes the stream with the diagnostic in a trailer or a final error message.
- Auth: the server's users through HTTP basic auth, with mode `none` allowed. TLS comes from the
  existing Spring server SSL. CORS is off by default and set by a server setting.
- Admission and cancellation: a client disconnect cancels the query, and the admission queue
  applies with HTTP 503 and `Retry-After`.
- Tests: route shapes against the native README examples, Arrow responses read by pyarrow,
  disconnect cancellation, auth.

## Capabilities

### New Capabilities
- `server/http-cypher`: the HTTP routes.

## Impact

`server` only, on Spring Web, which the server already ships.
