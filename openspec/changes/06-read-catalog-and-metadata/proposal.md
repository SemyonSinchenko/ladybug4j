# Proposal

## Why

Reading pages is insufficient without exact catalog and storage metadata. The implementation needs broad native-shaped catalog contracts but only the version-47 variants required to discover the benchmark’s tables, properties, relationships, and indexes must initially be concrete.

## What Changes

- Implement native-shaped `Catalog`, `CatalogEntry`, table/catalog entry, property, relationship group, index entry, logical/physical type, and ID contracts with versioned polymorphic deserialization.
- Decode storage-version-47 catalog variants needed by the LDBC schema: node tables, relationship groups/tables, property types, primary keys, relationship multiplicity/directions, index declarations, names, IDs, and dependencies.
- Parse benchmark schema logical types `INT64`, `STRING`, `DATE`, and metadata-only `TIMESTAMP`; preserve unknown valid type payloads only where frame boundaries are source-confirmed, otherwise reject.
- Implement storage-manager metadata discovery for node groups, relationship groups, column chunks, compression metadata, visibility/version metadata, page ranges, statistics, and opaque index storage buffers.
- Validate all IDs, ordinals, references, page ranges, counts, ownership, and duplicate names before publishing an immutable catalog snapshot.
- Preserve unsupported catalog entries and extensions through explicit typed placeholders when safe lengths are known. DDL mutation methods and catalog transactions remain placeholders.
- Expose catalog and storage metadata through stable inspect JSON including source offsets, support status, types, ranges, index declarations, and unresolved fields.
- Add C++-generated fixtures for the complete LDBC schema, each supported entry/type, indexes present/absent, both relationship directions, corrupt references, unknown entry tags, and metadata spanning page boundaries.
- Compare the decoded catalog with native `show_tables`/schema output and fixture manifests.

Acceptance requires exact discovery of all eight node tables, 23 relationship types, properties, directions, and index declarations in a clean `v0.21.1` LDBC database without reading column payload pages unnecessarily.

## Capabilities

### New Capabilities
- `catalog/native-metadata-read`: Immutable version-47 catalog and storage metadata needed to locate native tables, properties, relationships, statistics, and indexes.

### Modified Capabilities
None.

## Impact

Fills catalog/storage-manager contracts and enables subsequent node, CSR, and index readers. Catalog mutation and unsupported entry kinds remain visible placeholders.
