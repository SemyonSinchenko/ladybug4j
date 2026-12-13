# Proposal

Depends on: 013-add-storage-provider-spi, 019-add-parquet-reader.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

Apache GraphAr (incubating) is an open graph storage layout over Parquet chunks: vertex property
chunks, and edge chunks ordered as CSR, CSC or COO with offset chunks for the sorted forms. It is
written by Spark and other engines, so it fits the reset's Spark-executor and data-lake pitch
(maintainer decision 3) and gives the engine a graph format it does not have to convert.

There is no Ladybug4j measurement behind this change; the evidence is the maintainer's provider
list and the reuse of 019. Two existing facts shape it:

- CSR and CSC map to the packed one-hop expansion the native provider already implements; COO has
  no offsets and needs a derived adjacency built under the `DERIVED` pool, like rebuilt indexes and
  temporal adjacency (`storage/derived-structures`).
- GraphAr data is often stored in object stores; remote reads are decided in 028.

## What Changes

- Pin a GraphAr specification version (as the native tag is pinned) and its reference writer for
  fixtures, with provenance in a manifest.
- A GraphAr provider over the 019 reader: metadata files to catalog, vertex chunks to node scans,
  CSR and CSC edge chunks with offset chunks to packed expansion in both directions, COO through a
  derived adjacency, properties and statistics from Parquet metadata.
- Chunk geometry becomes the provider's morsel geometry (no global node-group size).
- A small committed fixture and the provider conformance kit run against it.

## Non-goals

- Writing GraphAr; remote storage (028); labels or features of GraphAr beyond what the pinned
  version defines and the conformance kit covers.

## Capabilities

### Modified Capabilities
- `storage/provider-contract`: a third provider; adjacency layouts beyond CSR.
- `storage/derived-structures`: derived adjacency for COO edges.
- `testing/storage-fixtures`: GraphAr fixtures and manifest.

## Impact

`storage` (or a provider module), `fixtures`, `tools` (fixture generator), `runtime-dependencies.json`.
