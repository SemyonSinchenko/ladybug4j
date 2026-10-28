# Site audit

## Support matrix and build manifest (task 4.3)

Commands:

```bash
timeout 300s ./gradlew :main:writeSupportMatrix --no-daemon
timeout 300s ./gradlew generateBuildManifest --no-daemon   # wrote build-manifest.json
timeout 300s ./gradlew checkBuildManifest --no-daemon      # build-manifest OK
git diff --stat -- support-matrix.json build-manifest.json
diff <(jq -c '.contracts[]' <HEAD support-matrix.json>) <(jq -c '.contracts[]' support-matrix.json)
```

`git diff --stat`: `support-matrix.json` and `build-manifest.json` each show 457 insertions and 11
deletions. The insertions are the new `"types"` array (37 rows, one per `LogicalTypeId`, ordered by
native code) plus the registry renames below.

`contracts` array: 387 entries before and after. The only differences are the task 4.1 registry
renames:

```
63c63
< {"area":"common","contract":"LogicalTypeId",...,"diagnosticId":"LBJ-common-logical-type-id",...}
---
> {"area":"common","contract":"LogicalTypeUtils",...,"diagnosticId":"LBJ-common-logical-type-utils",...}
76d75
< {"area":"common","contract":"PhysicalTypeId",...,"diagnosticId":"LBJ-common-physical-type-id",...}
95a95
> {"area":"common","contract":"Types",...,"diagnosticId":"LBJ-common-types",...}
```

`SupportStatus` keeps its entry (`LBJ-common-support-status`) unchanged. Its package is not part of
the serialized entry.

## Type vocabulary sites (task 3.4)

Scope: every definition site of the 81 rows `TYPE-<logical type>` (37), `TYPE-PHYS-*` (24),
`TYPE-WIDTH-*` (18), `TYPE-SUPPORT-EXPRESSION`, and `TYPE-SUPPORT-VECTOR-LAYOUT` in change 25's
`data/contract-facts.tsv`. Its sites cite the inventory commit `9036582`. Current locations are
relative to the module's `src/main/java/io/github/semyonsinchenko/ladybug4j/` directory.

Statuses: **deleted** (the definition no longer exists; callers read the contract table),
**reads table** (the site remains and takes its value from `common.contract.Types`), **decoder-local**
(a native width that differs from the table width stays next to its decoder and fixture tests).

### Status groups

| Group | Inventory site | Status | Now |
|---|---|---|---|
| S0 | `TYPE-WIDTH-INTERVAL`: no Java definition at the inventory commit | reads table | `common/contract/Types.java:125` (`INTERVAL` width 16); read by `storage/CatalogReader.java:869` and `storage/wal/WalPayloadDecoder.java:261` |
| S1 | `common/types/LogicalTypeId.java` (enum rows, `ALL_VALID`) | deleted | rows in `common/contract/Types.java:23-62`; `ALL_VALID` in `common/types/LogicalTypeUtils.java:15` |
| S2 | `common/types/PhysicalTypeId.java` (enum rows) | deleted | rows in `common/contract/Types.java:111-137` |
| S3 | `SerializedLogicalType` `LOGICAL_*`/`PHYSICAL_*` constants (`:24-62`) | deleted | every user converted (see "Constant users" below) |
| S4 | `SerializedLogicalType.fixedPayloadBytes` width switch (`:75-78`) | reads table | `common/compat/ser/SerializedLogicalType.java:40` (W0-decodable set stays explicit; width is `PhysicalTypeId.width()`) |
| S5 | `SerializedLogicalType.isKnownLogicalCode`/`isKnownPhysicalCode` ranges (`:90-100`) | reads table | `common/compat/ser/SerializedLogicalType.java:71`, `:76` |
| S6 | `SerializedLogicalType.logicalName`/`physicalName` switches (`:123-190`) | deleted | `SerializedLogicalType.java:100`, `:105` call `common/types/LogicalTypeUtils.java:100`, `:106` |
| S7 | `CatalogReader` `PHYSICAL_LIST/ARRAY/STRUCT`, `LOGICAL_DECIMAL`, category copies (`:81-86`) | deleted | `storage/CatalogReader.java:640` (nested check reads `PhysicalTypeId`); categories read `SerializedLogicalType.CATEGORY_*` |
| S8 | `CatalogReader.expectedPhysicalType` switch (`:715-739`) | reads table | `storage/CatalogReader.java:703` (logical-to-physical column); DECIMAL precision rule `:715` returns `PhysicalTypeId` codes |
| S9 | `CatalogReader.readOpaqueValueBody` widths (`:879`) | reads table | `storage/CatalogReader.java:869` (`id.width()`; the confirmed physical set stays decoder-local) |
| S10 | `Column.pairing` logical/physical codes and widths (`:392-453`) | reads table | `storage/Column.java:395` (class gate `:402`, physical type and width from the row) |
| S11 | `Column.pairing` INTERNAL_ID width 8 (`:461`) | decoder-local | `storage/Column.java:426`: on disk one 8-byte offset; the table's 16 is `internalID_t` in memory |
| S12 | `IndexKeyType.PHYSICAL_INT64/INT32/STRING` (`:20-22`) | deleted | `storage/IndexKeyType.java:28` (`KeyForm` and `PhysicalTypeId`); codecs switch on `KeyForm` (`storage/IndexKeyCodec.java:63`, `:97`, `:113`, `:199`, `:209`) |
| S13 | `IndexKeyType.fixedWidthOf` and `LOGICAL_DATE` (`:39-56`) | reads table | `storage/IndexKeyType.java:95`, `:88` |
| S14 | `processor.VectorLayouts` width switch (`:17-30`) | reads table | `processor/VectorLayouts.java:17` via `common/vector/VectorLayout.java:109` (`forPhysicalType`) |
| S15 | `LiteralExpressionEvaluator.layoutOf`, `FunctionExpressionEvaluator.resultLayout` widths | reads table | `expression/LiteralExpressionEvaluator.java:51`, `expression/FunctionExpressionEvaluator.java:116` (implemented kinds stay explicit; layouts from `forPhysicalType`) |
| S16 | `CastRules.fixedSize` (`:226-229`) | deleted | `function/CastRules.java:225` reads `physicalType().width()` |
| S17 | `FunctionRegistry.BENCHMARK_TYPES` (`:47`) | deleted | `function/FunctionRegistry.java:119`, `:182`; `binder/ExpressionBinder.java:273`, `:544`; `binder/QueryBinder.java:338` read `support() == TypeSupport.QUERY` |
| S18 | `UnsupportedTypes` Javadoc type list (`:8`) | deleted | `binder/UnsupportedTypes.java:8` points to the table's `QUERY` class |
| S19 | Published scope sentences `BinderContracts.BINDER` (`:29`), `CommonContracts.LOGICAL_TYPE` (`:143`) | reads table (test) | `binder/BinderContracts.java:29`, `common/CommonContracts.java:144`. The text is a published support-matrix scope; task 4.3 keeps `contracts` unchanged, so `main/src/test/.../SupportMatrixTest.java:119` asserts it names exactly the `QUERY` rows |
| S20 | `InternalId`, `Int128`, `NativeUuid` `NATIVE_BYTE_WIDTH = 16` | reads table | `common/compat/InternalId.java:28`, `common/compat/ser/Int128.java:18`, `common/compat/ser/NativeUuid.java:17` |
| S21 | `RowBuffer` INTERNAL_ID column width 8 (`:109`) | decoder-local | `processor/RowBuffer.java:109`: one 8-byte component of the SoA `(tableId, offset)` pair, not the 16-byte AoS width |

### Constant users of the deleted `SerializedLogicalType` constants (S3)

Maintainer decision (option 1): the constants are deleted, and every user reads the table. These
sites were not definition sites in the inventory.

- `storage/wal/WalPayloadDecoder.java:241`, `:318`, `:372`: the value-skip, logical-type, and
  primitive-read switches are exhaustive switches over `PhysicalTypeId` without `default`. The
  former `valuePayloadSkipBytes` width table, which the inventory missed, is deleted; skips use
  `PhysicalTypeId.width()` (`:261`).
- `storage/CatalogReader.java:816`: the literal-value decode switch over raw physical codes became an
  exhaustive switch over `PhysicalTypeId`. The inventory did not list it either.
- `storage/CsrGroup.java:303`, `storage/ChunkedNodeGroup.java:153`, `storage/RelTable.java:39`,
  `storage/RelTableScanState.java:159`: comparisons read `LogicalTypeId`/`PhysicalTypeId.nativeCode()`.
- Tests: `CodecDifferentialTest`, `ColumnOpenValidationTest`, `CsrPlaceholdersTest`,
  `IndexKeyTypeTest`, `NodeTableScanTest`, `SyntheticCsrTable`, `SyntheticScanTable`. Width helpers
  switch over `PhysicalTypeId` with their bodies unchanged.

`git grep -nE "SerializedLogicalType\.(LOGICAL|PHYSICAL)_|IndexKeyType\.PHYSICAL_|valuePayloadSkipBytes|BENCHMARK_TYPES" -- '*.java'`
finds nothing.

### Visible differences

- `IndexKeyType.fixedWidthOf` for unsupported keys now follows native `getFixedTypeSize`: INTERVAL
  16, JSON 16, ALP_EXCEPTION_FLOAT 8, ALP_EXCEPTION_DOUBLE 12 (before: 0). Only key types outside
  INT64/DATE/STRING are affected; they are marked unavailable before index content is read.

### Row coverage

| Row | Sites (inventory commit `9036582`) | Status groups |
|---|---|---|
| `TYPE-ANY` | LogicalTypeId.java:14, SerializedLogicalType.java:123, SerializedLogicalType.java:90, CatalogReader.java:715 | S1, S5, S6, S8 |
| `TYPE-NODE` | LogicalTypeId.java:15, SerializedLogicalType.java:124, SerializedLogicalType.java:91, CatalogReader.java:738 | S1, S5, S6, S8 |
| `TYPE-REL` | LogicalTypeId.java:16, SerializedLogicalType.java:125, SerializedLogicalType.java:91, CatalogReader.java:738 | S1, S5, S6, S8 |
| `TYPE-RECURSIVE_REL` | LogicalTypeId.java:17, SerializedLogicalType.java:126, SerializedLogicalType.java:91, CatalogReader.java:738 | S1, S5, S6, S8 |
| `TYPE-SERIAL` | LogicalTypeId.java:18, SerializedLogicalType.java:127, SerializedLogicalType.java:91, CatalogReader.java:717 | S1, S5, S6, S8 |
| `TYPE-BOOL` | LogicalTypeId.java:19, SerializedLogicalType.java:24, SerializedLogicalType.java:128, SerializedLogicalType.java:92, CatalogReader.java:716 | S1, S3, S5, S6, S8 |
| `TYPE-INT64` | LogicalTypeId.java:20, SerializedLogicalType.java:26, SerializedLogicalType.java:129, SerializedLogicalType.java:92, CatalogReader.java:717 | S1, S3, S5, S6, S8 |
| `TYPE-INT32` | LogicalTypeId.java:21, SerializedLogicalType.java:27, SerializedLogicalType.java:130, SerializedLogicalType.java:92, CatalogReader.java:719 | S1, S3, S5, S6, S8 |
| `TYPE-INT16` | LogicalTypeId.java:22, SerializedLogicalType.java:28, SerializedLogicalType.java:131, SerializedLogicalType.java:92, CatalogReader.java:720 | S1, S3, S5, S6, S8 |
| `TYPE-INT8` | LogicalTypeId.java:23, SerializedLogicalType.java:29, SerializedLogicalType.java:132, SerializedLogicalType.java:92, CatalogReader.java:721 | S1, S3, S5, S6, S8 |
| `TYPE-UINT64` | LogicalTypeId.java:24, SerializedLogicalType.java:30, SerializedLogicalType.java:133, SerializedLogicalType.java:92, CatalogReader.java:722 | S1, S3, S5, S6, S8 |
| `TYPE-UINT32` | LogicalTypeId.java:25, SerializedLogicalType.java:31, SerializedLogicalType.java:134, SerializedLogicalType.java:92, CatalogReader.java:723 | S1, S3, S5, S6, S8 |
| `TYPE-UINT16` | LogicalTypeId.java:26, SerializedLogicalType.java:32, SerializedLogicalType.java:135, SerializedLogicalType.java:92, CatalogReader.java:724 | S1, S3, S5, S6, S8 |
| `TYPE-UINT8` | LogicalTypeId.java:27, SerializedLogicalType.java:33, SerializedLogicalType.java:136, SerializedLogicalType.java:92, CatalogReader.java:725 | S1, S3, S5, S6, S8 |
| `TYPE-INT128` | LogicalTypeId.java:28, SerializedLogicalType.java:137, SerializedLogicalType.java:92, CatalogReader.java:726 | S1, S5, S6, S8 |
| `TYPE-DOUBLE` | LogicalTypeId.java:29, SerializedLogicalType.java:34, SerializedLogicalType.java:138, SerializedLogicalType.java:92, CatalogReader.java:727 | S1, S3, S5, S6, S8 |
| `TYPE-FLOAT` | LogicalTypeId.java:30, SerializedLogicalType.java:35, SerializedLogicalType.java:139, SerializedLogicalType.java:92, CatalogReader.java:728 | S1, S3, S5, S6, S8 |
| `TYPE-DATE` | LogicalTypeId.java:31, SerializedLogicalType.java:140, SerializedLogicalType.java:92, CatalogReader.java:719, Column.java:441 | S1, S5, S6, S8, S10 |
| `TYPE-TIMESTAMP` | LogicalTypeId.java:32, SerializedLogicalType.java:141, SerializedLogicalType.java:92, CatalogReader.java:718 | S1, S5, S6, S8 |
| `TYPE-TIMESTAMP_SEC` | LogicalTypeId.java:33, SerializedLogicalType.java:142, SerializedLogicalType.java:92, CatalogReader.java:718 | S1, S5, S6, S8 |
| `TYPE-TIMESTAMP_MS` | LogicalTypeId.java:34, SerializedLogicalType.java:143, SerializedLogicalType.java:92, CatalogReader.java:718 | S1, S5, S6, S8 |
| `TYPE-TIMESTAMP_NS` | LogicalTypeId.java:35, SerializedLogicalType.java:144, SerializedLogicalType.java:92, CatalogReader.java:718 | S1, S5, S6, S8 |
| `TYPE-TIMESTAMP_TZ` | LogicalTypeId.java:36, SerializedLogicalType.java:145, SerializedLogicalType.java:92, CatalogReader.java:718 | S1, S5, S6, S8 |
| `TYPE-INTERVAL` | LogicalTypeId.java:37, SerializedLogicalType.java:146, SerializedLogicalType.java:92, CatalogReader.java:729 | S1, S5, S6, S8 |
| `TYPE-DECIMAL` | LogicalTypeId.java:39, SerializedLogicalType.java:36, SerializedLogicalType.java:147, SerializedLogicalType.java:92, CatalogReader.java:734, CatalogReader.java:86 | S1, S3, S5, S6, S7, S8 |
| `TYPE-INTERNAL_ID` | LogicalTypeId.java:40, SerializedLogicalType.java:148, SerializedLogicalType.java:92, CatalogReader.java:730, Column.java:453 | S1, S5, S6, S8, S10 |
| `TYPE-UINT128` | LogicalTypeId.java:41, SerializedLogicalType.java:149, SerializedLogicalType.java:92, CatalogReader.java:731 | S1, S5, S6, S8 |
| `TYPE-STRING` | LogicalTypeId.java:42, SerializedLogicalType.java:37, SerializedLogicalType.java:150, SerializedLogicalType.java:93, CatalogReader.java:732 | S1, S3, S5, S6, S8 |
| `TYPE-BLOB` | LogicalTypeId.java:43, SerializedLogicalType.java:151, SerializedLogicalType.java:93, CatalogReader.java:732 | S1, S5, S6, S8 |
| `TYPE-LIST` | LogicalTypeId.java:44, SerializedLogicalType.java:152, SerializedLogicalType.java:93, CatalogReader.java:736 | S1, S5, S6, S8 |
| `TYPE-ARRAY` | LogicalTypeId.java:45, SerializedLogicalType.java:153, SerializedLogicalType.java:93, CatalogReader.java:737 | S1, S5, S6, S8 |
| `TYPE-STRUCT` | LogicalTypeId.java:46, SerializedLogicalType.java:154, SerializedLogicalType.java:93, CatalogReader.java:738 | S1, S5, S6, S8 |
| `TYPE-MAP` | LogicalTypeId.java:47, SerializedLogicalType.java:155, SerializedLogicalType.java:93, CatalogReader.java:736 | S1, S5, S6, S8 |
| `TYPE-UNION` | LogicalTypeId.java:48, SerializedLogicalType.java:156, SerializedLogicalType.java:93, CatalogReader.java:738 | S1, S5, S6, S8 |
| `TYPE-POINTER` | LogicalTypeId.java:49, SerializedLogicalType.java:157, SerializedLogicalType.java:94, CatalogReader.java:739 | S1, S5, S6, S8 |
| `TYPE-UUID` | LogicalTypeId.java:50, SerializedLogicalType.java:158, SerializedLogicalType.java:94, CatalogReader.java:726 | S1, S5, S6, S8 |
| `TYPE-JSON` | LogicalTypeId.java:51, SerializedLogicalType.java:159, SerializedLogicalType.java:94, CatalogReader.java:733 | S1, S5, S6, S8 |
| `TYPE-PHYS-ANY` | PhysicalTypeId.java:12, SerializedLogicalType.java:39, SerializedLogicalType.java:167, CatalogReader.java:715 | S2, S3, S6, S8 |
| `TYPE-PHYS-BOOL` | PhysicalTypeId.java:13, SerializedLogicalType.java:40, SerializedLogicalType.java:168, CatalogReader.java:716 | S2, S3, S6, S8 |
| `TYPE-PHYS-INT64` | PhysicalTypeId.java:14, SerializedLogicalType.java:41, SerializedLogicalType.java:169, CatalogReader.java:717 | S2, S3, S6, S8 |
| `TYPE-PHYS-INT32` | PhysicalTypeId.java:15, SerializedLogicalType.java:42, SerializedLogicalType.java:170, CatalogReader.java:719 | S2, S3, S6, S8 |
| `TYPE-PHYS-INT16` | PhysicalTypeId.java:16, SerializedLogicalType.java:43, SerializedLogicalType.java:171, CatalogReader.java:720 | S2, S3, S6, S8 |
| `TYPE-PHYS-INT8` | PhysicalTypeId.java:17, SerializedLogicalType.java:44, SerializedLogicalType.java:172, CatalogReader.java:721 | S2, S3, S6, S8 |
| `TYPE-PHYS-UINT64` | PhysicalTypeId.java:18, SerializedLogicalType.java:45, SerializedLogicalType.java:173, CatalogReader.java:722 | S2, S3, S6, S8 |
| `TYPE-PHYS-UINT32` | PhysicalTypeId.java:19, SerializedLogicalType.java:46, SerializedLogicalType.java:174, CatalogReader.java:723 | S2, S3, S6, S8 |
| `TYPE-PHYS-UINT16` | PhysicalTypeId.java:20, SerializedLogicalType.java:47, SerializedLogicalType.java:175, CatalogReader.java:724 | S2, S3, S6, S8 |
| `TYPE-PHYS-UINT8` | PhysicalTypeId.java:21, SerializedLogicalType.java:48, SerializedLogicalType.java:176, CatalogReader.java:725 | S2, S3, S6, S8 |
| `TYPE-PHYS-INT128` | PhysicalTypeId.java:22, SerializedLogicalType.java:49, SerializedLogicalType.java:177, CatalogReader.java:726 | S2, S3, S6, S8 |
| `TYPE-PHYS-DOUBLE` | PhysicalTypeId.java:23, SerializedLogicalType.java:50, SerializedLogicalType.java:178, CatalogReader.java:727 | S2, S3, S6, S8 |
| `TYPE-PHYS-FLOAT` | PhysicalTypeId.java:24, SerializedLogicalType.java:51, SerializedLogicalType.java:179, CatalogReader.java:728 | S2, S3, S6, S8 |
| `TYPE-PHYS-INTERVAL` | PhysicalTypeId.java:25, SerializedLogicalType.java:52, SerializedLogicalType.java:180, CatalogReader.java:729 | S2, S3, S6, S8 |
| `TYPE-PHYS-INTERNAL_ID` | PhysicalTypeId.java:26, SerializedLogicalType.java:53, SerializedLogicalType.java:181, CatalogReader.java:730 | S2, S3, S6, S8 |
| `TYPE-PHYS-ALP_EXCEPTION_FLOAT` | PhysicalTypeId.java:27, SerializedLogicalType.java:54, SerializedLogicalType.java:182 | S2, S3, S6 |
| `TYPE-PHYS-ALP_EXCEPTION_DOUBLE` | PhysicalTypeId.java:28, SerializedLogicalType.java:55, SerializedLogicalType.java:183, CatalogReader.java:879 | S2, S3, S6, S9 |
| `TYPE-PHYS-UINT128` | PhysicalTypeId.java:29, SerializedLogicalType.java:56, SerializedLogicalType.java:184, CatalogReader.java:731 | S2, S3, S6, S8 |
| `TYPE-PHYS-STRING` | PhysicalTypeId.java:30, SerializedLogicalType.java:57, SerializedLogicalType.java:185, CatalogReader.java:732 | S2, S3, S6, S8 |
| `TYPE-PHYS-JSON` | PhysicalTypeId.java:31, SerializedLogicalType.java:58, SerializedLogicalType.java:186, CatalogReader.java:733 | S2, S3, S6, S8 |
| `TYPE-PHYS-LIST` | PhysicalTypeId.java:32, SerializedLogicalType.java:59, SerializedLogicalType.java:187, CatalogReader.java:83 | S2, S3, S6, S7 |
| `TYPE-PHYS-ARRAY` | PhysicalTypeId.java:33, SerializedLogicalType.java:60, SerializedLogicalType.java:188, CatalogReader.java:84 | S2, S3, S6, S7 |
| `TYPE-PHYS-STRUCT` | PhysicalTypeId.java:34, SerializedLogicalType.java:61, SerializedLogicalType.java:189, CatalogReader.java:85 | S2, S3, S6, S7 |
| `TYPE-PHYS-POINTER` | PhysicalTypeId.java:35, SerializedLogicalType.java:62, SerializedLogicalType.java:190, CatalogReader.java:739 | S2, S3, S6, S8 |
| `TYPE-WIDTH-BOOL` | SerializedLogicalType.java:75, IndexKeyType.java:52, VectorLayouts.java:25, Column.java:448 | S4, S10, S13, S14 |
| `TYPE-WIDTH-INT8` | SerializedLogicalType.java:75, IndexKeyType.java:52, VectorLayouts.java:29, Column.java:416 | S4, S10, S13, S14 |
| `TYPE-WIDTH-UINT8` | SerializedLogicalType.java:75, IndexKeyType.java:52, VectorLayouts.java:29, Column.java:432 | S4, S10, S13, S14 |
| `TYPE-WIDTH-INT16` | SerializedLogicalType.java:76, IndexKeyType.java:53, VectorLayouts.java:28, Column.java:412, CastRules.java:229 | S4, S10, S13, S14, S16 |
| `TYPE-WIDTH-UINT16` | SerializedLogicalType.java:76, IndexKeyType.java:53, VectorLayouts.java:28, Column.java:428, CastRules.java:229 | S4, S10, S13, S14, S16 |
| `TYPE-WIDTH-INT32` | SerializedLogicalType.java:77, IndexKeyType.java:54, VectorLayouts.java:27, Column.java:408, CastRules.java:228, FunctionExpressionEvaluator.java:119 | S4, S10, S13, S14, S15, S16 |
| `TYPE-WIDTH-UINT32` | SerializedLogicalType.java:77, IndexKeyType.java:54, VectorLayouts.java:27, Column.java:424, CastRules.java:228 | S4, S10, S13, S14, S16 |
| `TYPE-WIDTH-FLOAT` | SerializedLogicalType.java:77, IndexKeyType.java:54, VectorLayouts.java:27, Column.java:440 | S4, S10, S13, S14 |
| `TYPE-WIDTH-INT64` | SerializedLogicalType.java:78, IndexKeyType.java:55, VectorLayouts.java:26, Column.java:404, CastRules.java:227, LiteralExpressionEvaluator.java:52, IndexKeyType.java:20 | S4, S10, S12, S13, S14, S15, S16 |
| `TYPE-WIDTH-UINT64` | SerializedLogicalType.java:78, IndexKeyType.java:55, VectorLayouts.java:26, Column.java:420, CastRules.java:227 | S4, S10, S13, S14, S16 |
| `TYPE-WIDTH-DOUBLE` | SerializedLogicalType.java:78, IndexKeyType.java:55, VectorLayouts.java:26, Column.java:436 | S4, S10, S13, S14 |
| `TYPE-WIDTH-DATE` | Column.java:441, LiteralExpressionEvaluator.java:53, IndexKeyType.java:21 | S10, S12, S15 |
| `TYPE-WIDTH-INT128` | Int128.java:17, CastRules.java:226, IndexKeyType.java:56 | S13, S16, S20 |
| `TYPE-WIDTH-UINT128` | CastRules.java:226, IndexKeyType.java:55 | S13, S16 |
| `TYPE-WIDTH-INTERNAL_ID` | InternalId.java:27, Column.java:461, IndexKeyType.java:55, RowBuffer.java:109 | S11, S13, S20, S21 |
| `TYPE-WIDTH-UUID` | NativeUuid.java:16 | S20 |
| `TYPE-WIDTH-STRING` | VectorLayouts.java:30, Column.java:452, IndexKeyType.java:22 | S10, S12, S14 |
| `TYPE-WIDTH-INTERVAL` | - (no Java definition) | S0 |
| `TYPE-SUPPORT-EXPRESSION` | FunctionRegistry.java:47, UnsupportedTypes.java:8, BinderContracts.java:29, CommonContracts.java:143 | S17, S18, S19 |
| `TYPE-SUPPORT-VECTOR-LAYOUT` | VectorLayouts.java:17, LiteralExpressionEvaluator.java:50, FunctionExpressionEvaluator.java:118 | S14, S15 |

Rows: 81. Sites without a status: 0.

## Final gates (task 5.1)

| Command | Result |
|---|---|
| `timeout 600s ./gradlew checkFormat --no-daemon` | exit 0 |
| `timeout 600s ./gradlew check --no-daemon` | `BUILD SUCCESSFUL`; every subproject test task ran or was up to date from an identical-input run |
| `timeout 300s ./gradlew checkBuildManifest --no-daemon` | `build-manifest OK` |
| `git diff --check` | exit 0 |
| `timeout 30s openspec validate 28-add-contract-type-table --strict` | `Change '28-add-contract-type-table' is valid` |
| `sha256sum -c contract.sha256` (contract directory) | `OK` for `HUMAN_OWNED`, `SupportStatus.java`, `Types.java` |

Not run: benchmarks and JMH (no hot-path performance claim is made). One parallel module run saw
`common` `QueryCancellationHarnessTest.cancellationRacingAnInFlightTransferRollsBackAndReturnsToBaseline`
fail for both lifetime modes; it passed alone and in every later run. It is a memory cancellation
race test and unrelated to the type tables.
