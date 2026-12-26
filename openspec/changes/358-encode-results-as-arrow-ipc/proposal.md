# Proposal

Draft stub from the Arrow Flight request after change 315 (2026-12-26). Unplaced. The base for
drafts 359 (Flight SQL) and 360 (HTTP endpoints).

## Why

A remote client that wants columnar results needs the Arrow IPC stream format. That format is the
payload of Arrow Flight `DoGet` and of an `application/vnd.apache.arrow.stream` HTTP response.

We measured on 2026-12-26 on AWS c7i.4xlarge host A, LDBC SF1, `MATCH (c:Comment) RETURN c.ID,
c.length` (2,052,169 rows), with `threads=12`:

| path | median |
|---|---|
| in-process Arrow units | 6 ms |
| the Bolt server path, fastest client | 53 ms |
| the Neo4j Python driver | 20-23 s |

An IPC stream carries the same buffers as the in-process export, so a remote client can come close
to the in-process cost.

The engine already encodes Arrow IPC messages without Arrow Java for spill files
(`common/spill/IpcMessages`, schema and record-batch messages, metadata V5). Result export goes
through the C Data Interface only (`main/arrow-export`).

## What Changes

- An Arrow IPC stream writer for a query result: one schema message, then one record-batch message
  per unit of the built-in `arrow` result format, then the end-of-stream marker.
  - Units are the ones the C export publishes, with the same schema and type mapping
    (`main/arrow-export`), including extension metadata (`arrow.uuid`, graph values).
  - The same counted conversions apply: INTERVAL to month_day_nano and UUID to big-endian bytes.
  - Dictionary messages are written if the export ever publishes dictionaries.
- The metadata encoder moves out of `common.spill` into a shared package. Spill and results use
  one encoder and do not keep a second copy.
- Each record-batch body is written straight from the unit's buffers: 8-byte padding, no
  compression, no staging copy of the body. The unit's leases are released once its bytes are
  written or the write fails.
  - Bytes copied into a transport buffer (gRPC, a servlet stream) are counted under a reported copy
    reason.
- The Java API gives a result an IPC writer to an `OutputStream` or `WritableByteChannel`, and a
  per-unit form (header bytes plus body slices) that a framed transport (Flight's `FlightData`)
  can use without re-parsing.
  - Cancellation, close order and failure mid-stream follow `main/arrow-export`.
- Tests:
  - IPC bytes read by pyarrow equal the C-export table of the same query, for every type of the
    export mapping, including nested, graph values, nulls and empty results.
  - An Arrow Java reader in the `arrow` module's tests checks the same.
  - An allocation-budget test covers the per-batch writer path.

## Capabilities

### Modified Capabilities
- `main/arrow-export`: the IPC stream form of a result.
- `common/spill`: the shared IPC encoder.

## Impact

`common`, `main`, `python` tests. No new runtime dependency.
