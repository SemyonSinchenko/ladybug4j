# Proposal: Fetch properties by ID in the storage SPI

Status: draft stub, from the maintainer's research request on a Neo4j Community analytical plugin (2026-12-30): a separate GPLv3 project that keeps Neo4j's topology as an in-memory CSR inside the Neo4j JVM and reads properties lazily from Neo4j's store through a ladybug4j storage provider. No Neo4j code reaches this repository; every change below is generic and must be used by a built-in. Not implemented; unplaced.

## Why

A provider whose properties live in a row store (Neo4j: a linked chain of property records per
entity, strings and arrays in dynamic stores) has no cheap column scan; reading a property costs a
few random page reads per entity, so the only cheap plan reads properties for few, known IDs. The
SPI offers no such call:

- `NodeTableScan` has `openRange`/`next` (range scans, semi-masked) and the one-row
  `lookup(offset)` (requirement "One-row node lookup" of `storage/provider-contract`).
- Relationship properties are read only inside the extend (`RelTableSource.scan` projections);
  nothing reads them later by relationship ID.

## What Changes (candidate)

1. A worker-local batch fetch on node sources: properties `columnIds` for the internal IDs of a
   vector under its selection, written densely into an output chunk, nulls for invisible rows, in
   input order (duplicates kept).
2. The same for relationship tables by relationship `_ID` (CSR position or provider rel ID).
3. The native provider implements both (page-grouped decode of the requested offsets), with
   scalar differential tests against scan-then-join results, sliced and sparse selections, and an
   allocation-budget test.
4. The in-memory test sources implement them, so the provider conformance kit of 330 covers them.

## Scope

`storage` (SPI, native), `processor` (scan scratch). Consumed by 462.
