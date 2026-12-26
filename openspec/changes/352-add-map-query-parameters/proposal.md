# Proposal

Status: draft stub from change 313 (2026-12-26, maintainer decision 6). Unplaced.

Depends on: 313-add-bolt-protocol-plugin.

## Why

Bolt drivers send map parameters often (`UNWIND $rows AS row`, `CREATE (n $props)`-style property
maps in read queries, `WHERE n.id IN $filter.ids`). `QueryParameters` has scalar and list forms
only, so the Bolt plugin fails a `RUN` with a map parameter with a client error.

## What Changes

- A map (or struct) parameter form in `QueryParameters`, bound as native binds a map literal
  parameter (STRUCT of its keys, or MAP when the keys are not names), with nested lists and maps.
- The Bolt plugin maps PackStream maps onto it.

## Capabilities

### Modified Capabilities
- `main/client-session`: query parameters.
- `binder/...`: parameter binding of nested values.
