# Design

## Context

See `proposal.md` for the motivation. Change 25's report
(`openspec/changes/archive/2026-10-28-25-analyze-refactoring-opportunities/report.md`,
"Human part: proposed contract surface" and `data/contract-facts.tsv`) is the input inventory.
Its findings that shape this design:

- Logical type codes are defined up to four times: `common/types/LogicalTypeId`, the
  `SerializedLogicalType` `LOGICAL_*` constants, the `logicalName()` switch and the
  `isKnownLogicalCode` ranges, `CatalogReader.expectedPhysicalType`, and literal codes in
  `Column` and `IndexKeyType`. Physical codes are defined three times.
- Widths come from up to six independent tables: `SerializedLogicalType.fixedPayloadBytes`,
  `IndexKeyType.fixedWidthOf`, `processor.VectorLayouts`, `Column.pairing`,
  `CastRules.fixedSize`, and the literal and function evaluators.
- Type support is decided per layer. The binder and the function registry use
  `FunctionRegistry.BENCHMARK_TYPES` (`INTERNAL_ID, BOOL, INT64, STRING, DATE`). The column
  decoder pairs 14 logical types in `Column.pairing`. `VectorLayouts` admits 13 physical types.
  `TIMESTAMP*`, `SERIAL`, and `BLOB` are declared in catalogs but decoded by no reader.
- Report C5 was decided: the level names are those of `SupportStatus`
  (`IMPLEMENTED`, `PARTIAL`, `PLACEHOLDER`).
- Report C6 was fixed by change 25.1. `IndexKeyType.fixedWidthOf` now agrees with the native
  widths, so this change can derive it from the table.
- Placement recommendation: package `common.contract`, not a new subproject.

Constraints from `AGENTS.md`: contract files hold only enums, records, and `static final`
constants. They are human-owned and checked by `contract.sha256`. Agents create them only in
changes 28–29 and never update the hash afterwards on their own.

The `ladybug/` checkout is at `v0.21.2-103`, not the pinned tag. Every native fact in the
table must be read from the tag, for example `git -C ladybug show v0.21.1:<path>`. The sources
are `src/include/common/types/types.h` (enum codes),
`src/common/types/types.cpp` (`getFixedTypeSize`, `LogicalTypeUtils::toString`), and
`src/common/arrow/arrow_converter.cpp` (`setArrowFormat`).

## Goals / Non-Goals

**Goals:**
- One file, `Types.java`, that a maintainer can review as tables: logical types, physical
  types, Arrow formats, and support classes.
- Every type-identity, width, and support decision in main code reads those tables (see the
  specs).
- Guard tests that make a silent edit of the contract fail `check`.

**Non-Goals:**
- Wiring the Arrow column into result export. `ArrowVectorView.fieldOf` stays latent until
  change 35, which reads `ArrowFormat` from the table.
- The index-key support set (`IndexKeyType`: INT64, DATE, STRING). It is an index capability
  and belongs to change 29's index table. Only its widths move here.
- Type category codes (`CATEGORY_INTERNAL`, `CATEGORY_UDT`). They stay in
  `SerializedLogicalType`. `CatalogReader` reads them from there instead of its own copies.
- Little-endian `ValueLayout` declarations and the alignment of reader layouts
  (`TYPE-ALIGNMENT`), which are change 29.
- Converting old-style switches over the moved enums. Change 30 does that. This change
  converts only the switches it rewrites anyway.

## Decisions

### D1. Files and placement

`common/src/main/java/io/github/semyonsinchenko/ladybug4j/common/contract/` holds:

| File | Content |
|---|---|
| `Types.java` | final holder class with nested enums `LogicalTypeId`, `PhysicalTypeId`, `ArrowFormat`, `TypeSupport`, and the constant `VARIABLE = -1` |
| `SupportStatus.java` | moved unchanged from `common.support` |
| `HUMAN_OWNED` | `SupportStatus.java` and `Types.java`, one per line |
| `contract.sha256` | `sha256sum` output for `HUMAN_OWNED` and both Java files, sorted by name |

`SupportStatus` moves because `TypeSupport` must reference it, and contract files may
reference only contract types. Its three names are already a published contract (every
`support-matrix.json` entry), so making it human-owned matches its role. Callers change only
their import (12 files).

Alternatives:
- A `contract` subproject. Rejected for the reasons in the report: it adds an edge from every
  runtime module and changes `DependencyScannerTest`, and the build would still not stop
  imports inside one module any better than the architecture test does.
- `HUMAN_OWNED` and the hash at the repository root. Rejected: next to the files they guard,
  `sha256sum -c contract.sha256` runs in place, and `AGENTS.md` names them `contract/...`.

### D2. Keep the native enum names, nested in `Types`

The proposal asks for "one enum written as a table" in `Types.java`. Java requires the public
top-level type of `Types.java` to be named `Types`. Making the logical type enum itself
`Types` would rename the native `LogicalTypeID` concept in about 70 files, and `Types type`
reads badly. Instead `Types` is a final holder class with a private constructor, and the table
is its nested enum `Types.LogicalTypeId`. Callers change one import line:
`import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;`. The old
`common.types.LogicalTypeId` and `common.types.PhysicalTypeId` are deleted, not aliased.

The logical table reads like this (illustrative; values are set by D4 to D6):

```java
public enum LogicalTypeId {
  //            code  physical                    arrow                         support                since
  BOOL(         22,   PhysicalTypeId.BOOL,        ArrowFormat.BOOLEAN,          TypeSupport.QUERY,     "19"),
  INT32(        24,   PhysicalTypeId.INT32,       ArrowFormat.INT32,            TypeSupport.SCAN,      "07"),
  TIMESTAMP(    35,   PhysicalTypeId.INT64,       ArrowFormat.TIMESTAMP_MICRO,  TypeSupport.CATALOG,   "06"),
  DECIMAL(      41,   null,                       ArrowFormat.DECIMAL,          TypeSupport.NONE,      "02"),
  ...
}
```

Width and alignment are columns of `PhysicalTypeId`, not repeated per logical row. Two
logical rows with the same physical type cannot then disagree on width, and no consistency
test is needed. Callers read `type.physicalType().width()`.

The members that are not table data leave the enum, because contract files contain no
behavior:
- `isNested()`, `isNumerical()`, and `ALL_VALID` (native `getAllValidLogicTypeIDs` order, a
  `java.util.List`);
- the by-code lookups that callers now do through `StableCodes.byCode`.

They move to a new `common.types.LogicalTypeUtils`, named after the native class that owns the
same functions. It has:
- `logicalByCode(int)` and `physicalByCode(int)`, which fail with `FormatException` on an
  unknown code;
- `nameOrUnknown(int)`, which returns `LOGICAL<n>` or `PHYSICAL<n>` exactly as the old name
  switches did, so diagnostic text does not change.

The contract enums do not implement `common.compat.StableCode`, because that would import a
non-contract type. Their identity is the explicit `nativeCode` column and the constant name.
That still satisfies "Stable identifiers" (no ordinals). `StableCodes` callers and tests over
these two enums switch to `LogicalTypeUtils`.

Alternative: a separate file per enum. Rejected because the maintainer would then need four
files to review one type.

### D3. Support classes instead of a level column plus per-layer sets

One `SupportStatus` per row cannot keep behavior unchanged: `INT32` (decoded by `Column`) and
`TIMESTAMP` (declared only) are both `PARTIAL` but behave differently. Each layer would then
have to keep its own set, which is the duplication this change removes. So each row carries a
`TypeSupport` class, and each class carries its status as a column:

| Class | Status | Meaning | Read by |
|---|---|---|---|
| `QUERY` | `IMPLEMENTED` | bound, evaluated, and returned within Q1 | binder (`QueryBinder`, `ExpressionBinder`), `FunctionRegistry` overload implementation |
| `SCAN` | `PARTIAL` | stored values decode into vectors; no expressions | `Column` layout gate |
| `CATALOG` | `PARTIAL` | declared in catalog metadata; values are not read | (none: rejected by both gates) |
| `NONE` | `PLACEHOLDER` | vocabulary and diagnostics only | (none) |

A class carries its published scope sentence as a `String` column, used for the support-matrix
rows.

Alternatives:
- A level column plus a separate "reach" column. Rejected: both state the same fact twice and
  need a consistency test.
- A level column only, with the layers keeping their sets. Rejected for the reason above.

The rows today are (D7 checks the provenance values against the archived changes):

- `QUERY`: `INTERNAL_ID`, `BOOL`, `INT64`, `STRING`, `DATE`.
- `SCAN`: `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, `FLOAT`.
  These are the `Column.pairing` set minus the `QUERY` types.
- `CATALOG`: every row `CatalogReader.readLogicalType` accepts as a declared property type but
  no decoder reads: `ANY`, `SERIAL`, `INT128`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS`,
  `TIMESTAMP_NS`, `TIMESTAMP_TZ`, `INTERVAL`, `DECIMAL`, `UINT128`, `BLOB`, `POINTER`, `UUID`,
  and `JSON` (maintainer decision recorded in `native-facts.md`). Any row the catalog reader
  rejects is `NONE`.
- `NONE`: every other row, that is, the nested types `NODE`, `REL`, `RECURSIVE_REL`, `LIST`,
  `ARRAY`, `STRUCT`, `MAP`, and `UNION`, which the catalog reader rejects through
  `NestedTypes`. The binder's internal use of `ANY` for untyped null literals is not a support
  claim and is unchanged. `NODE` and `REL` stay
  `NONE` as values. The function registry's existing pattern-identity special case for them
  (`FunctionRegistry.java:131`) stays an explicit line next to the `QUERY` check.

`Column` keeps its pairing switch, because decoding is decoder mechanics. Before pairing, it
checks the row's class and rejects `CATALOG` and `NONE` with the existing diagnostic. A storage
test asserts that `pairing` succeeds for exactly the `SCAN` and `QUERY` rows. A future edit to
either side then fails the test.

### D4. Physical widths and alignment

`width` is native `PhysicalTypeUtils::getFixedTypeSize` of `v0.21.1`, or `Types.VARIABLE`
where native has no fixed size (it reaches `UNREACHABLE_CODE`). Per the tag:

- `BOOL`/`INT8`/`UINT8` are 1, `INT16`/`UINT16` are 2, `INT32`/`UINT32`/`FLOAT` are 4,
  `INT64`/`UINT64`/`DOUBLE` are 8, and `INT128`/`UINT128`/`INTERVAL`/`INTERNAL_ID` are 16.
- `JSON` is `sizeof(string_t)`.
- `ALP_EXCEPTION_FLOAT` and `ALP_EXCEPTION_DOUBLE` are `EncodeException<T>::sizeInBytes()`,
  read from the tag source and not guessed.
- `ANY`, `STRING`, `LIST`, `ARRAY`, `STRUCT`, and `POINTER` are variable.

The `BOOL` row's comment states that execution vectors bit-pack booleans (Arrow), while 1 is
the native and serialized value width.

`alignment` is 1 on every row, following the report (`TYPE-ALIGNMENT`): every reader uses
unaligned access. Keeping it as a column makes a future aligned fast path a visible contract
edit.

Callers that read the width:
- `SerializedLogicalType.fixedPayloadBytes`, which keeps returning -1 for types W0 does not
  decode;
- `IndexKeyType.fixedWidthOf`;
- `CastRules.fixedSize`;
- a new `VectorLayout.forPhysicalType(PhysicalTypeId)` in `common.vector`, which replaces the
  width switches in `processor.VectorLayouts`, `LiteralExpressionEvaluator.layoutOf`, and
  `FunctionExpressionEvaluator.resultLayout`. The evaluators keep their checks of which kinds
  they implement, but not the widths.

Native on-disk widths that differ from the table stay decoder-local with their fixture tests,
for example the 8-byte stored `INTERNAL_ID` offset in `Column` and the index readers.

All of these run once per column, layout, or plan. Kernel loops keep their JDK constants
(`Long.BYTES` and the like) and do not read enum fields per value.

### D5. Arrow format column

`ArrowFormat` is a contract enum whose constants carry the C Data Interface format string that
native `ArrowConverter::setArrowFormat` (`v0.21.1`, `fallbackExtensionTypes = false`) writes:

- `BOOLEAN` `b`; `INT8`, `INT16`, `INT32`, and `INT64` are `c`, `s`, `i`, and `l`;
  `UINT8`, `UINT16`, `UINT32`, and `UINT64` are `C`, `S`, `I`, and `L`;
- `FLOAT` `f`; `DOUBLE` `g`; `DECIMAL128_38_0` `d:38,0` (`INT128`);
- `DATE_DAY` `tdD`; `TIMESTAMP_SEC`, `_MILLI`, `_MICRO`, and `_NANO` are `tss:`, `tsm:`,
  `tsu:`, and `tsn:`; `TIMESTAMP_MICRO_UTC` `tsu:UTC`; `DURATION_MICRO` `tDu` (`INTERVAL`);
- `UUID` `w:16` (with the `arrow.uuid` extension metadata, recorded in the row comment);
  `UTF8` `u`; `BINARY` `z`.

Parameterized constants carry the prefix native writes and are completed from extra type
information at export time:
- `DECIMAL` (`d:<precision>,<scale>`);
- `LIST` (`+l`);
- `FIXED_SIZE_LIST` (`+w:<n>`);
- `MAP` (`+m`);
- `STRUCT` (`+s`): `STRUCT`, `NODE`, `REL`, `RECURSIVE_REL`, and `INTERNAL_ID`, whose children
  are `offset` and `table` of INT64;
- `UNION`, with the format read from `setArrowFormatForUnion` at the tag.

`NOT_EXPORTABLE` (empty format) covers the `default` branch of `setArrowFormat`: `ANY`,
`POINTER`, `UINT128`, and `JSON`.

`SERIAL` maps to `INT64` as in native. This replaces the report's "proposed" Arrow column with
native truth, which matters because change 35 must agree with native Arrow output.

### D6. Provenance column

`since` is a `String` change number (`"07"`, `"25.1"`, `"28"`), because `25.1` is not an
integer. The proposed values:
- `QUERY` rows are `"19"`: the physical pipeline runtime first returned values of these types
  end to end. Binding alone (12) and evaluation alone (18) did not.
- `SCAN` rows are `"07"`.
- `CATALOG` rows are `"06"`.
- `NONE` rows are `"02"`.

The implementer verifies each against the archived proposals and specs. For example, if
`DOUBLE`/`FLOAT` decoding arrived in 16 rather than 07, the value is 16. If an archived record
contradicts a class assignment in D3, the implementer stops and escalates (AGENTS.md).

A test maps each value to exactly one directory under `openspec/changes/archive/` (by its
`NN-` or `NN-N-` prefix after the date) or under `openspec/changes/`.

### D7. Guard tests

Three test classes:

**`common/.../contract/ContractSurfaceTest`.** Its working directory is the `common` project
directory, so it finds the sources at `src/main/java/.../common/contract/`.
- File list: every `*.java` file in the directory appears in `HUMAN_OWNED`, every entry
  exists, and there are no duplicates.
- Hash: it parses `contract.sha256` and requires exactly the files in `HUMAN_OWNED` plus
  `HUMAN_OWNED` itself, sorted. It recomputes SHA-256 over the raw bytes and reports each
  mismatching file by name.
- Shape, by reflection over the loaded classes:
  - each top-level and nested type is an enum, a record, or a final class whose only
    constructor is private and takes no arguments;
  - fields follow the spec;
  - methods are only the compiler-generated enum and record members plus public no-argument
    instance methods. For each such method and each enum constant, invoking it returns the
    value of the private field with the same name.
- Source scan. Comments are stripped, then the scan:
  - rejects the keywords `if`, `switch`, `for`, `while`, `do`, `throw`, `try`, `new`
    (except in an enum constant list, where there is none), and `static {`;
  - rejects any `import` line;
  - rejects any qualified name outside `java.lang` and `io.github.semyonsinchenko.ladybug4j.common.contract`.
  Reflection cannot see method bodies, so this scan is what catches behavior.
- Negative tests run the same checks over small inline fixture sources and classes under
  `src/test/resources` and in the test source set, and assert that each rule reports its
  violation.

**`common/.../contract/TypesTest`.** It replaces `LogicalTypeTest`'s code and name checks and
keeps their pinned tag data. It covers:
- the logical and physical codes, names, and pairings;
- widths (D4);
- Arrow formats (D5);
- class to status (D3);
- the D3 class assignment as a literal expected list;
- `since` against the archive (D6).

**`storage/...ColumnTypeSupportTest`.** It asserts that `Column` pairs exactly the `SCAN` and
`QUERY` rows.

The binder's existing `BinderPlaceholdersTest` and the oracle corpus tests already pin the
rejection text. They must pass unchanged.

### D8. Formatting

google-java-format collapses column alignment, which would destroy the table form. The
contract directory is excluded from `projectJavaSources()` in the root `build.gradle.kts`, so
`formatJava` and `checkFormat` skip it. The contract hash protects those files instead, and
their layout is the maintainer's. The exclusion is one `exclude(...)` line naming the
package path.

### D9. Support matrix

`SupportMatrix.toJson` gains a top-level `"types"` array after `"contracts"`, with one object
per `LogicalTypeId` row ordered by native code. The fields are:
- `name`, `nativeCode`, and `physicalType` (`null` for `DECIMAL`);
- `width` and `alignment` (`"variable"` for `VARIABLE`; `null` without a physical type);
- `arrowFormat` (the constant name);
- `support`, `status`, `since`, and `scope`.

The serialization stays hand-written and deterministic like the existing entries.

No test today checks that the committed `support-matrix.json` equals the generator output.
`SupportMatrixTest` gains one: it compares `toJson(LadybugSupportRegistry.build())` with the
committed file at `../support-matrix.json` byte for byte. Without it, "generated from the
table" would not be enforced. `build-manifest.json` is regenerated through the existing
`generate-build-manifest.py`.

The support registry changes as well:
- `CommonContracts` replaces its `LogicalTypeId` and `PhysicalTypeId` entries with one `Types`
  entry, and adds `LogicalTypeUtils`. `SupportStatus` keeps its entry under the new package.
- `ContractCoverage` counts public top-level types, so the nested enums need no entries.
- The architecture map (`main/src/test/resources/architecture/architecture-map.md`) gets the
  same renames.
- `FunctionRegistry.BENCHMARK_TYPES` is deleted. The `binder` `UnsupportedTypes` Javadoc and
  the `LogicalType` Javadoc point to the table instead of listing types.

## Risks / Trade-offs

- **[Wide mechanical diff, about 100 files of import changes]** → Do it in one commit per
  module group with the build green after each, and change nothing else in those files.
  Change 30 owns switch conversions.
- **[The formatter exclusion lets badly formatted Java into the build]** → Only the hashed
  contract files are excluded. Any edit to them already needs a maintainer hash update.
- **[The source-scan shape check is heuristic]** → It is paired with reflection, and the
  negative tests show each rule fires. The contract files are small and human-reviewed, so the
  check is a tripwire, not a parser.
- **[Diagnostic text drift from replacing the name switches]** → `nameOrUnknown` reproduces the
  `LOGICAL<n>`/`PHYSICAL<n>` fallbacks. The existing catalog, WAL, and inspector fixture tests
  pin the rendered names.
- **[Provenance values are judgments]** → D6 states the rule. A wrong value is a
  maintainer-reviewable edit, and nothing in the engine branches on it.
- **[An agent "fixes" a hash failure by regenerating `contract.sha256`]** → `AGENTS.md`
  forbids it. The failure message names the file and says that a maintainer must update the
  hash.

## Migration Plan

None. This is internal and behavior-preserving. The only visible changes are the new
`"types"` rows in `support-matrix.json` and `build-manifest.json`, and the renamed
`CommonContracts` registry entries. Both are recorded by this change's specs.

## Open Questions

- The exact `UNION` Arrow format prefix (`+ud:` or `+us:`) is read from the tag during
  implementation. It does not affect any spec scenario or task.
