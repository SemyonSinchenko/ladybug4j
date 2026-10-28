# Native facts for the contract type table

Every value below was read from tag `v0.21.1` with `git -C ladybug show v0.21.1:<path>`. The
checkout itself is at `v0.21.2-103-g213d9036b` and was not used. Paths are relative to the
`ladybug/` checkout.

## Logical type codes and names

Codes: `src/include/common/types/types.h:191-237` (`enum class LogicalTypeID : uint8_t`).
Names: `src/common/types/types.cpp:986-1063` (`LogicalTypeUtils::toString(LogicalTypeID)`). Every
name equals the enumerator name.

Physical type: `src/common/types/types.cpp:818-921` (`LogicalType::getPhysicalType`).

| Logical | Code | `types.h` line | Physical (`getPhysicalType`) | `types.cpp` line |
|---|---:|---:|---|---:|
| ANY | 0 | 192 | ANY | 821-823 |
| NODE | 10 | 193 | STRUCT | 909-914 |
| REL | 11 | 194 | STRUCT | 909-914 |
| RECURSIVE_REL | 12 | 195 | STRUCT | 909-914 |
| SERIAL | 13 | 198 | INT64 | 832-834 |
| BOOL | 22 | 200 | BOOL | 824-826 |
| INT64 | 23 | 201 | INT64 | 833-834 |
| INT32 | 24 | 202 | INT32 | 837-838 |
| INT16 | 25 | 203 | INT16 | 840-841 |
| INT8 | 26 | 204 | INT8 | 843-844 |
| UINT64 | 27 | 205 | UINT64 | 846-847 |
| UINT32 | 28 | 206 | UINT32 | 849-850 |
| UINT16 | 29 | 207 | UINT16 | 852-853 |
| UINT8 | 30 | 208 | UINT8 | 855-856 |
| INT128 | 31 | 209 | INT128 | 859-860 |
| DOUBLE | 32 | 210 | DOUBLE | 862-863 |
| FLOAT | 33 | 211 | FLOAT | 865-866 |
| DATE | 34 | 212 | INT32 | 836-838 |
| TIMESTAMP | 35 | 213 | INT64 | 831-834 |
| TIMESTAMP_SEC | 36 | 214 | INT64 | 830-834 |
| TIMESTAMP_MS | 37 | 215 | INT64 | 827-834 |
| TIMESTAMP_NS | 38 | 216 | INT64 | 828-834 |
| TIMESTAMP_TZ | 39 | 217 | INT64 | 829-834 |
| INTERVAL | 40 | 218 | INTERVAL | 886-887 |
| DECIMAL | 41 | 219 | by precision: <=4 INT16, <=9 INT32, <=18 INT64, <=38 INT128 | 868-885 |
| INTERNAL_ID | 42 | 220 | INTERNAL_ID | 889-890 |
| UINT128 | 43 | 221 | UINT128 | 892-893 |
| STRING | 50 | 223 | STRING | 895-897 |
| BLOB | 51 | 224 | STRING | 895-897 |
| LIST | 52 | 226 | LIST | 902-904 |
| ARRAY | 53 | 227 | ARRAY | 906-907 |
| STRUCT | 54 | 228 | STRUCT | 909-914 |
| MAP | 55 | 229 | LIST | 902-904 |
| UNION | 56 | 230 | STRUCT | 909-914 |
| POINTER | 58 | 231 | POINTER | 916-917 |
| UUID | 59 | 233 | INT128 | 858-860 |
| JSON | 60 | 235 | JSON | 899-900 |

## Physical type codes and fixed widths

Codes: `src/include/common/types/types.h:239-267` (`enum class PhysicalTypeID : uint8_t`).
Widths: `src/common/types/types.cpp:288-329` (`PhysicalTypeUtils::getFixedTypeSize`). The
`default` branch (line 326-327) is `UNREACHABLE_CODE`, so types without a case have no fixed size
and are `VARIABLE` in the table.

| Physical | Code | `types.h` line | Width | `types.cpp` line | Width source |
|---|---:|---:|---:|---:|---|
| ANY | 0 | 241 | variable | 326 | default branch |
| BOOL | 1 | 242 | 1 | 290-291 | `sizeof(bool)` |
| INT64 | 2 | 243 | 8 | 292-293 | `sizeof(int64_t)` |
| INT32 | 3 | 244 | 4 | 294-295 | `sizeof(int32_t)` |
| INT16 | 4 | 245 | 2 | 296-297 | `sizeof(int16_t)` |
| INT8 | 5 | 246 | 1 | 298-299 | `sizeof(int8_t)` |
| UINT64 | 6 | 247 | 8 | 300-301 | `sizeof(uint64_t)` |
| UINT32 | 7 | 248 | 4 | 302-303 | `sizeof(uint32_t)` |
| UINT16 | 8 | 249 | 2 | 304-305 | `sizeof(uint16_t)` |
| UINT8 | 9 | 250 | 1 | 306-307 | `sizeof(uint8_t)` |
| INT128 | 10 | 251 | 16 | 308-309 | `sizeof(int128_t)` |
| DOUBLE | 11 | 252 | 8 | 310-311 | `sizeof(double)` |
| FLOAT | 12 | 253 | 4 | 312-313 | `sizeof(float)` |
| INTERVAL | 13 | 254 | 16 | 314-315 | `sizeof(interval_t)`, see below |
| INTERNAL_ID | 14 | 255 | 16 | 316-317 | `sizeof(internalID_t)`, see below |
| ALP_EXCEPTION_FLOAT | 15 | 256 | 8 | 322-323 | `EncodeException<float>::sizeInBytes()`, see below |
| ALP_EXCEPTION_DOUBLE | 16 | 257 | 12 | 324-325 | `EncodeException<double>::sizeInBytes()`, see below |
| UINT128 | 17 | 258 | 16 | 318-319 | `sizeof(uint128_t)` |
| STRING | 20 | 261 | variable | 326 | default branch |
| JSON | 21 | 262 | 16 | 320-321 | `sizeof(string_t)`, see below |
| LIST | 22 | 263 | variable | 326 | default branch |
| ARRAY | 23 | 264 | variable | 326 | default branch |
| STRUCT | 24 | 265 | variable | 326 | default branch |
| POINTER | 25 | 266 | variable | 326 | default branch |

Struct sizes behind the `sizeof` rows (LP64, x86-64):

- `interval_t` (`src/include/common/types/interval_t.h:37-40`): `int32_t months`, `int32_t days`,
  `int64_t micros` = 16 bytes, no padding.
- `internalID_t` (`src/include/common/types/types.h:97-99`): `offset_t offset` (`uint64_t`, line
  86), `table_id_t tableID` (`oid_t` = `uint64_t`, line 78) = 16 bytes.
- `string_t` (`src/include/common/types/string_t.h:12-22`): `uint32_t len`,
  `uint8_t prefix[PREFIX_LENGTH = 4]`, and a union of `uint8_t data[INLINED_SUFFIX_LENGTH = 8]`
  with `uint64_t overflowPtr` = 4 + 4 + 8 = 16 bytes, 8-aligned, no tail padding.
- `EncodeException<T>::sizeInBytes()` (`src/include/storage/compression/float_compression.h:20-24`)
  is `sizeof(value) + sizeof(posInChunk)` with `T value` and `uint32_t posInChunk`. It adds the
  field sizes and excludes struct padding: float 4 + 4 = 8, double 8 + 4 = 12.

Alignment is 1 on every physical row. That is a Ladybug4j rule (report `TYPE-ALIGNMENT`: every
reader uses unaligned access), not a native fact.

## Arrow formats

Source: `src/common/arrow/arrow_converter.cpp`, `ArrowConverter::setArrowFormat` (lines 147-291)
with `fallbackExtensionTypes = false`.

| Logical | Format | Line | `ArrowFormat` constant |
|---|---|---:|---|
| BOOL | `b` | 150-151 | BOOLEAN |
| INT128 | `d:38,0` | 153-154 | DECIMAL128_38_0 |
| SERIAL, INT64 | `l` | 156-158 | INT64 |
| INT32 | `i` | 160-161 | INT32 |
| INT16 | `s` | 163-164 | INT16 |
| INT8 | `c` | 166-167 | INT8 |
| UINT64 | `L` | 169-170 | UINT64 |
| UINT32 | `I` | 172-173 | UINT32 |
| UINT16 | `S` | 175-176 | UINT16 |
| UINT8 | `C` | 178-179 | UINT8 |
| DOUBLE | `g` | 181-182 | DOUBLE |
| FLOAT | `f` | 184-185 | FLOAT |
| DECIMAL | `d:<precision>,<scale>` | 187-190 | DECIMAL (prefix `d:`) |
| DATE | `tdD` | 192-193 | DATE_DAY |
| TIMESTAMP_MS | `tsm:` | 195-196 | TIMESTAMP_MILLI |
| TIMESTAMP_NS | `tsn:` | 198-199 | TIMESTAMP_NANO |
| TIMESTAMP_SEC | `tss:` | 201-202 | TIMESTAMP_SEC |
| TIMESTAMP_TZ | `tsu:UTC` | 204-206 | TIMESTAMP_MICRO_UTC |
| TIMESTAMP | `tsu:` | 208-209 | TIMESTAMP_MICRO |
| INTERVAL | `tDu` | 211-212 | DURATION_MICRO |
| UUID | `w:16`, metadata `ARROW:extension:name=arrow.uuid`, `ARROW:extension:metadata=""` | 214-220 | UUID |
| STRING | `u` | 223-224 | UTF8 |
| BLOB | `z` | 226-227 | BINARY |
| LIST | `+l`, one child `l` | 229-241 | LIST |
| ARRAY | `+w:<numElements>`, one child `l` | 242-255 | FIXED_SIZE_LIST (prefix `+w:`) |
| MAP | `+m`, one child `entries` | 256-275 | MAP |
| STRUCT, NODE, REL, RECURSIVE_REL | `+s` (`setArrowFormatForStruct`, line 83) | 276-281 | STRUCT |
| INTERNAL_ID | `+s` with children `offset` and `table`, both INT64 `l` (`setArrowFormatForInternalID`, lines 126-145) | 282-284 | STRUCT |
| UNION | `+ud:0,1,...` (`setArrowFormatForUnion`, lines 103-124: `"+ud"`, then `":"` before field 0 and `","` before every later field index) | 285-287 | UNION (prefix `+ud:`) |
| ANY, POINTER, UINT128, JSON | none: `default` throws `"{} cannot be exported to arrow."` | 288-289 | NOT_EXPORTABLE |

This resolves the design's open question: the `UNION` prefix is `+ud:` (dense union).

## Support class and provenance evidence (task 1.2)

### `Column.pairing` (`storage/.../Column.java:392-462`)

It decodes exactly 14 logical codes: INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8,
DOUBLE, FLOAT, DATE (literal `34`), BOOL, STRING, and INTERNAL_ID (literal `42`). Every other code
goes to the `default` branch and fails with `UnsupportedFeatureException` ("no decodable value body
for the logical/physical pairing").

- `QUERY` (`INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`) equals `FunctionRegistry.BENCHMARK_TYPES`.
- `SCAN` (`INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`) is
  the pairing set minus `QUERY`. This confirms D3.

### Provenance

- `SCAN` = `"07"`: the archived 07 spec
  (`archive/2026-10-21-07-read-node-columns/specs/storage/native-node-scan/spec.md:60`) decodes "the
  benchmark fixed-width column types `INT64` and `DATE`, plus any other fixed-width physical type
  whose value body the shared serialized-type vocabulary already supports". `git log -S
  LOGICAL_UINT8 -- storage/src/main` first shows the unsigned/float pairings in commit `62efbbe`
  ("feat: node scan", change 07). This confirms D6.
- `QUERY` = `"19"`: kept per D6. Binding (12) and evaluation (18) predate the end-to-end return.
- `NONE` = `"02"`: change 02 mirrors the native contracts (`2026-10-13-02-mirror-ladybug-contracts`).

### `CATALOG`: unresolved, escalated

`CatalogReader.readLogicalType` (`storage/.../CatalogReader.java:621-678`) accepts every known
logical code whose physical type is not LIST, ARRAY, or STRUCT and whose category is not UDT. Its
`expectedPhysicalType` (`:712-741`) validates the pair for all of them. So the reader accepts these
non-decoded rows as declared property types:

`ANY`, `SERIAL`, `INT128`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`, `TIMESTAMP_NS`,
`TIMESTAMP_TZ`, `INTERVAL`, `DECIMAL`, `UINT128`, `BLOB`, `POINTER`, `UUID`, and `JSON`.

The archived record and the fixtures claim less:

- The archived 06 spec
  (`archive/2026-10-19-06-read-catalog-and-metadata/specs/catalog/native-metadata-read/spec.md:94-98`)
  decodes "`INT64`, `STRING`, and `DATE` as concrete metadata-only types, and `TIMESTAMP` as a parsed
  frame with explicit value-unsupported status". It names no other metadata-only type.
- The catalog fixtures (`fixtures/native-v47/catalog/**`) declare only `INT64`, `STRING`, `DATE`, and
  `TIMESTAMP` properties, plus the built-in `JSON` type-set entry. No fixture declares `SERIAL`,
  `BLOB`, or `TIMESTAMP_SEC`/`_MS`/`_NS`/`_TZ`.

D3's original `CATALOG` list (`SERIAL`, five `TIMESTAMP*`, `BLOB`) matched neither the reader's
accepted set nor the archived/fixture set.

**Maintainer decision (2026-10-28): code truth.** `CATALOG` is every row the catalog reader
accepts and no decoder reads, which is the 15 rows above. `since` is `"06"`, the change that
delivered `CatalogReader.readLogicalType`. `design.md` D3 was corrected to match.

### Final assignment

| Class | Status | Rows | `since` |
|---|---|---|---|
| `QUERY` | `IMPLEMENTED` | INTERNAL_ID, BOOL, INT64, STRING, DATE | `"19"` |
| `SCAN` | `PARTIAL` | INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, DOUBLE, FLOAT | `"07"` |
| `CATALOG` | `PARTIAL` | ANY, SERIAL, INT128, TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ, INTERVAL, DECIMAL, UINT128, BLOB, POINTER, UUID, JSON | `"06"` |
| `NONE` | `PLACEHOLDER` | NODE, REL, RECURSIVE_REL, LIST, ARRAY, STRUCT, MAP, UNION (rejected by `CatalogReader` through `NestedTypes`, `:647-655`) | `"02"` |
