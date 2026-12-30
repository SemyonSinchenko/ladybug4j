# Proposal: Refresh provider snapshots and overlay topology changes

Status: draft stub, from the maintainer's research request on a Neo4j Community analytical plugin (2026-12-30): a separate GPLv3 project that keeps Neo4j's topology as an in-memory CSR inside the Neo4j JVM and reads properties lazily from Neo4j's store through a ladybug4j storage provider. No Neo4j code reaches this repository; every change below is generic and must be used by a built-in. Not implemented; unplaced.

Depends on: 466 (database-level derived budget).

## Why

The plugin keeps topology in memory and reads properties live. Neo4j Community reads are
read-committed, so after any commit the in-memory topology and the live properties disagree
(deleted nodes, added or removed relationships). A `StorageHandle` is immutable for its life, and
the only refresh is to open a new database.

## What Changes (candidate)

1. A handle may report a newer version; the engine opens a successor handle, routes new
   executions to it, and closes the old one after its last read (no blocking of running queries).
2. Optional topology overlay on the SPI: inserted and deleted relationships and nodes since the
   CSR was built, applied by the extend and the node scan as a delta (deleted rows through the
   existing visibility path, inserted edges as a small per-node side list), merged into a new CSR
   past a threshold. With it a provider's results are as consistent as the host's own
   read-committed reads.
3. Fallback without an overlay: refuse or rebuild when the provider reports the source changed
   (the existing `requireUnchanged` pattern).
4. A built-in user: the in-memory provider of 330 (appending Arrow batches).

## Scope

`storage` (SPI), `graph` (extend over a delta), `main` (handle succession), `processor`.
