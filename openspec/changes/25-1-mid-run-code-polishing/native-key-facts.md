# Native index-key facts at v0.21.1

Read with `git show v0.21.1:<path>` in the `ladybug/` checkout (tag `v0.21.1` =
commit `17a70e51c31b50d30231da32154d9ff4bef0d95f`; the working tree itself is at
`v0.21.2-103-g213d9036b` and was not used). Every fact below agrees with the
design's Context section and D5, so task 4.2 proceeds unchanged.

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
- `PhysicalTypeUtils::getFixedTypeSize` (`src/common/types/types.cpp:288-327`) returns
  `sizeof(int128_t)` for INT128, `sizeof(interval_t)` for INTERVAL,
  `sizeof(internalID_t)` for INTERNAL_ID, and `sizeof(uint128_t)` for UINT128.
- `int128_t` is `{ uint64_t low; int64_t high; }` (`src/include/common/types/int128_t.h:21-23`),
  and `uint128_t` is `{ uint64_t low; uint64_t high; }`
  (`src/include/common/types/uint128_t.h:15-17`). Both are 16 bytes.

## Types the hash index is instantiated for

- `src/storage/index/hash_index.cpp:497-509`: `HashIndex<T>` is explicitly instantiated
  for `int64_t`, `int32_t`, `int16_t`, `int8_t`, `uint64_t`, `uint32_t`, `uint16_t`,
  `uint8_t`, `double`, `float`, `int128_t`, `uint128_t`, and `string_t`.
- `PrimaryKeyIndex::PrimaryKeyIndex` (`src/storage/index/hash_index.cpp:529-621`) visits
  `indexInfo.keyDataTypes[0]` with three arms: `string_t`, `HashablePrimitive T`, and
  `auto -> UNREACHABLE_CODE`.
- `HashablePrimitive` (`src/include/common/types/types.h:169-171`) is
  integral-but-not-bool, floating point, `int128_t`, or `uint128_t`.
- `TypeUtils::visit` maps `PhysicalTypeID::INTERNAL_ID` to `internalID_t()`
  (`src/include/common/type_utils.h:269-270`). That is not a `HashablePrimitive`, so an
  INTERNAL_ID key reaches `UNREACHABLE_CODE`. Native code never builds a hash index over
  INTERNAL_ID, nor over BOOL, INTERVAL, or any nested type.
- A slot entry stores the key as `T key` (`src/include/storage/index/hash_index_slot.h:57-58`).
  The key width in a slot is therefore `sizeof(T)`: 16 for `int128_t` and `uint128_t`.
