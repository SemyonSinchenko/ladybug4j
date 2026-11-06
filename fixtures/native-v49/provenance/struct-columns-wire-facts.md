# STRUCT, MAP and UNION column wire facts at Ladybug v0.22.1 (storage version 49)

Source: `src/storage/table/struct_column.cpp`, `src/storage/table/struct_chunk_data.cpp`,
`src/storage/table/list_chunk_data.cpp`, and the committed `fixtures/native-v49/node-scan/scan-struct-db`
built by `tools/generate-node-scan-fixtures.py` with the released `lbug` v0.22.1
(`lbug_cli-linux-x86_64.tar.gz`, asset SHA-256
`554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`, reported version `Lbug 0.22.1`).

## Chunk order

- A STRUCT column chunk segment is a parent chunk plus `struct_children` in declaration order
  (`struct_chunk_data.cpp:68-81`). The parent stores only the null side-chunk (no data pages); the
  parent `LogicalType` is the complete struct type, and each child chunk carries its field's type.
- Every child chunk is row-aligned with the parent: `numValues` equals the parent's for the same
  segment. `ChunkedNodeGroup.validateStructChildren` already checks the count, each field type, and
  the row alignment at open.
- A MAP is a LIST chunk of a `STRUCT(KEY, VALUE)` chunk, so it follows the list layout with a struct
  element. Native renders a map as `{k=v, ...}`, a struct as `{field: value, ...}`, a list/array as
  `[e1,e2]`, and a union as its active member value only (empty for a null union); per-column
  native CSV captures for every column, plus `union_tag` for the union columns, are committed in
  the node-scan fixture directory and compared against the decoded values.
- A UNION is a STRUCT chunk whose child 0 is the `UINT16` tag (`LogicalType::UNION` prepends the
  `tag` field). The tag value is the member index; the remaining children are the members in
  declaration order, all row-aligned, and inactive member bytes are present but never read.

## Nulls

- The struct parent's null chunk is authoritative for the struct value. Native clears every field's
  validity under a null parent on read (`struct_column.cpp:68-69`,
  `ValueVector::setNullFieldsOfNullStructs`); a valid struct with null fields stores those field
  nulls in the child null chunks.
- UNION is excluded from that rule (`nullsCoverFields`, `value_vector.cpp:505-508`), so a null union
  row is distinguished only by the parent null bit and its active member may itself be null.
- In `scan-struct-db` native writes no field bytes under a null struct parent (zero null parents
  with non-null stored field bytes across `st`, `ns` and `los`). The "Null struct over stored field
  values" case is therefore derived: the manifest's `struct-null-parent-over-field-bytes` negative
  sets a valid row's parent null bit over its stored field bytes, and the storage test asserts the
  scan masks them.

## Verified by generation

`tools/generate-node-scan-fixtures.py --database scan-struct-db` builds the database twice, requires
every byte outside the recorded non-reproducible ranges (database ID and free-page geometry) to
match, decodes every chunk and compares the result against the recipe rows (null parents, null
fields, null union members, duplicate map keys, duplicate structs in an array, same-typed union
members with tag 1), and records the database, expected values, `count(S)` and `table_info('S')` in
`fixtures/native-v49/node-scan/node-scan-manifest.json`. `--check` re-verifies all of it offline.

Native CSV output renders a union as its member value only, so a null union and a valid union with a
null member render identically; the byte-level decode against the recipe is the authority for the
union columns.

## Uninitialized compression-metadata padding

`CompressionMetadata` stores its `min` and `max` in fixed 16-byte buffers
(`src/include/common/types/compression_metadata.h`); native fills only the
physical value width. For a 16-bit integer chunk - the UNION tag child
(`UINT16`, INTEGER_BITPACKING) - and for the data-less constant chunks of a
struct parent, the remaining bytes of those buffers are left uninitialized, so
the catalog and metadata pages that embed them differ between two builds of the
same recipe. `scan-struct-db` therefore excludes header page zero bytes 49.., the
whole catalog and metadata page ranges, and the free-page list from its
build-to-build comparison, and enforces the rest of the bytes plus the decoded
table facts and every decoded row.

Neither decoder reads those bytes: the Python reference decoder
(`decode_storage_value`, `packing_info`) and the Java reader
(`storage/Codec`/`Column` compression metadata) read `min`/`max` only at the
chunk's physical width (2 bytes for `UINT16`). This is pinned twice in the
manifest: generation applies the recorded `paddingMutation` (the last padding
byte of the `S.u3` tag chunk's max buffer) and requires every decoded row to be
unchanged, `--check` repeats the comparison, and
`StructScanFixtureTest.recordedPaddingMutationKeepsDecodedRows` applies the same
mutation to a copy and compares the scanned rows.
