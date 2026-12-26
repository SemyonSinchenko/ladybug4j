# Proposal

Status: draft stub from change 313 (2026-12-26, maintainer decision 1). Unplaced.

Depends on: 313-add-bolt-protocol-plugin.

## Why

Change 313 implements Bolt 5.0-5.4. The maintainer's target is Bolt 4.4 and every 5.x: 4.4 for
older drivers and tools, 5.5+ for current drivers, which expect GQL status objects
(`gql_status`, `description`, diagnostic records) in `FAILURE` and notifications, and synthesize a
generic status (`50N42`) when a 5.4 server sends none.

## What Changes

- Bolt 4.4: authentication in `HELLO`, the 4.x structures (`DateTime` 0x46 with local seconds,
  `DateTimeZoneId` 0x66), no element ids, `PULL`/`DISCARD` with `n` and `qid`, `ROUTE` 4.4 shape.
- Bolt 5.5-5.x: GQL status codes for every engine diagnostic the plugin maps today (a table beside
  the Neo4j status codes), and the protocol changes of each minor.
- Version negotiation over the full range, including the manifest-style handshake of newer drivers.

## Capabilities

### Modified Capabilities
- `bolt/protocol`.
