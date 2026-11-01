# Native index-key facts at v0.22.1

Read at tag `v0.22.1` (commit `9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) in the `ladybug/`
checkout, which is at that tag. Paths are relative to `ladybug/`; line numbers are at `v0.22.1`.
Every fact below is unchanged from `v0.21.1`: `types.h`, `type_utils.h`, `int128_t.h`,
`uint128_t.h`, and `hash_index_slot.h` keep their layouts, and `hash_index.cpp` changed only the
slot disk arrays' shadowing flag (writer behavior). `v0.22.1` adds a pre-0.21 lookup position for
STRING keys; see `index-wire-facts.md`, section 2.

## `PhysicalTypeID` codes

`src/include/common/types/types.h:239-267` (`enum class PhysicalTypeID : uint8_t`):

| Code | Name |
|---|---|
| 0 | ANY |
| 1 | BOOL |
| 2 | INT64 |
| 3 | INT32 |
| 4 | INT16 |
| 5 | INT8 |
| 6 | UINT64 |
| 7 | UINT32 |
| 8 | UINT16 |
| 9 | UINT8 |
| 10 | INT128 |
| 11 | DOUBLE |
| 12 | FLOAT |
| 13 | INTERVAL |
| 14 | INTERNAL_ID |
| 15 | ALP_EXCEPTION_FLOAT |
| 16 | ALP_EXCEPTION_DOUBLE |
| 17 | UINT128 |
| 20 | STRING |
| 21 | JSON |
| 22 | LIST |
| 23 | ARRAY |
| 24 | STRUCT |
| 25 | POINTER |

## Value sizes

- `internalID_t` is `{ offset_t offset; table_id_t tableID; }`
  (`src/include/common/types/types.h:97-99`). `offset_t = uint64_t` (line 86), and
  `table_id_t = oid_t = uint64_t` (lines 78 and 63). So `sizeof(internalID_t)` is 16.
- `PhysicalTypeUtils::getFixedTypeSize` (`src/common/types/types.cpp:285-326`) returns
  `sizeof(int128_t)` for INT128, `sizeof(interval_t)` for INTERVAL,
  `sizeof(internalID_t)` for INTERNAL_ID, and `sizeof(uint128_t)` for UINT128.
- `int128_t` is `{ uint64_t low; int64_t high; }` (`src/include/common/types/int128_t.h:21-23`),
  and `uint128_t` is `{ uint64_t low; uint64_t high; }`
  (`src/include/common/types/uint128_t.h:15-17`). Both are 16 bytes.

## Types the hash index is instantiated for

- `src/storage/index/hash_index.cpp:497-509`: `HashIndex<T>` is explicitly instantiated
  for `int64_t`, `int32_t`, `int16_t`, `int8_t`, `uint64_t`, `uint32_t`, `uint16_t`,
  `uint8_t`, `double`, `float`, `int128_t`, `uint128_t`, and `string_t`.
- `PrimaryKeyIndex::PrimaryKeyIndex` (`src/storage/index/hash_index.cpp:529-625`) visits
  `indexInfo.keyDataTypes[0]` (`TypeUtils::visit` at `:608-624`) with three arms: `string_t`, `HashablePrimitive T`, and
  `auto -> UNREACHABLE_CODE`.
- `HashablePrimitive` (`src/include/common/types/types.h:169-171`) is
  integral-but-not-bool, floating point, `int128_t`, or `uint128_t`.
- `TypeUtils::visit` maps `PhysicalTypeID::INTERNAL_ID` to `internalID_t()`
  (`src/include/common/type_utils.h:269-270`). That is not a `HashablePrimitive`, so an
  INTERNAL_ID key reaches `UNREACHABLE_CODE`. Native code never builds a hash index over
  INTERNAL_ID, nor over BOOL, INTERVAL, or any nested type.
- A slot entry stores the key as `T key` followed by `offset_t value` (`SlotEntry<T>`,
  `src/include/storage/index/hash_index_slot.h:56-71`, fields at `:69-70`).
  The key width in a slot is therefore `sizeof(T)`: 16 for `int128_t` and `uint128_t`.
