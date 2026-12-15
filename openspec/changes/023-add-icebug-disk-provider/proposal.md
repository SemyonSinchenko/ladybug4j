# Proposal

Depends on: 017-add-storage-provider-spi, 022-add-parquet-reader.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

icebug-disk is Ladybug's own Parquet CSR table format, and native `v0.22.1` already knows it:

- Native catalogs carry a table storage format (`ICEBUG_DISK = 1`, `LANCE = 2`). Ladybug4j decodes
  the field and refuses such tables (`storage/native-ladybug` "Table storage format"; refusals in `NodeTable`, `RelGroup` and `StorageMetadataReader`).
- The Hugging Face LSQB dataset ships icebug-disk tables. Legacy change 104.7 D1 did not use them because
  that needed "a new schema and COPY" under the parity goal; under the new thesis they are a ready
  first real fixture for a Parquet CSR provider.
- No index is stored with these tables, so every open would rebuild what queries need. Rebuild cost
  is real at scale: change 149's temporal adjacency costs 17 B per edge and about 12.5 s at 100 M
  edges (AWS, temporal workload). Persisted derived structures were ruled out by the prototype rule
  "no on-disk Ladybug4j formats" (change 10 D5).

## What Changes

- Verify at the pinned tag how native `v0.22.1` lays out and reads icebug-disk tables (catalog
  fields, file naming, CSR offset and neighbour columns, properties), and record the facts in
  `fixtures/native-v49/provenance/`.
- An icebug-disk provider over the 022 reader: node scans, packed one-hop expansion from the CSR
  columns, properties, statistics from Parquet metadata, derived indexes through
  `storage/derived-structures`.
- Mixed databases: a native catalog whose tables are partly native and partly icebug-disk dispatch
  per table through the provider SPI.
- A small committed fixture built from (a slice of) the LSQB icebug-disk tables, with a manifest,
  and the provider conformance kit run against it.
- Decide in the design whether derived structures may be persisted next to the data; that needs
  the maintainer's approval of an on-disk Ladybug4j format.

## Non-goals

- Lance tables (030); writing icebug-disk; remote storage.

## Capabilities

### Modified Capabilities
- `storage/native-ladybug`: catalog dispatch of externally stored tables.
- `storage/provider-contract`: a second file-backed provider.
- `storage/derived-structures`: rebuild for provider tables without indexes.
- `testing/storage-fixtures`: icebug-disk fixture and manifest.
- `benchmark/workloads`: LSQB from icebug-disk tables.

## Impact

`storage`, `catalog`, `fixtures`, `tools` (fixture slicing), `benchmark` (dataset builder).
