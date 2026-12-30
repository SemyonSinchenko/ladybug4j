# Proposal: Fetch properties late by measured cost

Status: draft stub, from the maintainer's research request on a Neo4j Community analytical plugin (2026-12-30): a separate GPLv3 project that keeps Neo4j's topology as an in-memory CSR inside the Neo4j JVM and reads properties lazily from Neo4j's store through a ladybug4j storage provider. No Neo4j code reaches this repository; every change below is generic and must be used by a built-in. Not implemented; unplaced.

Depends on: 461-fetch-properties-by-id-in-the-storage-spi; 463 for provider costs (the native-only
version can land first).

## Why

`planner/logical-query` "Property collection" requires every property to be read by the operator
that binds its node or relationship; a neighbour's properties come through an ID hash join with a
(semi-masked) node-table scan. That is right for a columnar store with zone maps and wrong for a
row store, and it also decodes columns early for native when a `LIMIT`, top-k, a selective join
or an aggregation by node discards most rows (wide strings, remote columns over S3).

## What Changes (candidate)

1. A logical and physical "fetch properties" operator over an internal-ID expression, placeable
   anywhere above the binding operator; the binding operator then produces only the ID and the
   properties its own predicates need.
2. A built-in placement rule: properties a filter reads are fetched right before that filter
   (one property at a time in conjunct order); output-only properties move above joins that drop
   rows, `LIMIT`/top-k, `DISTINCT` and aggregates keyed by node ID (with
   `AggregateKeysByNodeId`).
3. Neighbour properties choose between the ID hash join with a semi-masked scan and a direct fetch
   by ID, by cost.
4. The "Property collection" requirement is modified by this change's delta; golden plans updated.
5. Gate: native on LDBC/LSQB/custom (no regression) and on queries returning wide strings after
   `LIMIT` or top-k (expected win); opt-in rule first if the gate is mixed.

## Scope

`planner`, `optimizer`, `processor`, `codegen` (a fused stage may not cross a fetch).
