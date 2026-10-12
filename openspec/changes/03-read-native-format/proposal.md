# Proposal

## Why

All storage, WAL, index, and oracle work depends on byte-exact primitive serialization and safe page access for Ladybug `v0.21.1`. The existing prose targets a newer storage version and cannot be used unchanged.

## What Changes

- Re-derive primitive and database-header behavior from Ladybug tag `v0.21.1`, storage version 47, normal non-`DESER_DEBUG` little-endian LP64 build. Record source paths and golden offsets beside each implementation.
- Implement bounded readers for native integer widths, booleans, enums, float bits, int128/UUID, strings, vectors, optional values, and polymorphic tags without implicit alignment.
- Implement checked `PageRange`, page-file access, fixed geometry validation, read-only mapping/pread abstraction, pin/lease contracts, and overflow-safe offset calculations.
- Parse page-zero magic, storage version, catalog/metadata page ranges, database identity, and every version-47 header field confirmed by source/fixtures. Reject version 48 and all unknown geometry instead of applying the newer specification.
- Implement compatibility manifests containing Ladybug tag, storage version, ABI, endian, page size, vector capacity, node-group geometry, checksum mode, fixture generation command, and hashes.
- Add a read-only format inspector with stable JSON and human output. It may report unresolved payloads as bounded opaque ranges but may not infer fields.
- Generate C++ fixtures for every primitive, boundary value, empty/non-empty string/vector, valid header, corrupt magic/version/ranges, truncated pages, and arithmetic overflow.
- Fuzz truncation and declared lengths; enforce allocation limits before allocation. Parsing never initializes query execution or modifies the file.
- Keep catalog objects, table metadata, codecs, indexes, WAL, shadow recovery, and writes behind their stage-02 contracts until later changes.

Acceptance requires Java offsets/values to match all `v0.21.1` golden fixtures byte-for-byte and malformed files to fail deterministically with bounded resource use. Passing this stage earns F0 only; it makes no WAL, shadow, catalog, or query-read claim.

## Capabilities

### New Capabilities
- `format/native-v47`: Safe primitive serialization, page access, header validation, and inspection for Ladybug storage version 47.

### Modified Capabilities
None.

## Impact

Adds the independent format/page foundation used by WAL, catalog, tables, codecs, and indexes. It corrects the project target from the newer analyzed commit to the selected native tag.
