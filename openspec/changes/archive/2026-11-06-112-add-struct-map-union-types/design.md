# Design

## Context

See proposal.md for motivation and scope. Changes 108 and 109 are archived (`archive/2026-11-04-108-add-nested-value-vectors`, `archive/2026-11-04-109-add-list-and-array-types`); 110 and 111 add nothing nested. Inspection on 2026-11-05 found these starting points (paths are under the module's main package):

- **Contract.** `common/contract/Types.java:56-58`: STRUCT, MAP (physical LIST) and UNION (physical STRUCT) are `NONE`, provenance `"02"`; LIST/ARRAY are `QUERY`/`"109"` (lines 54-55). The `contract.sha256` file hashes the four HUMAN_OWNED files. `Limits.MAX_NESTING_DEPTH = 32` is the only nesting limit. `VectorLayout.MAX_UNION_MEMBERS = 128` (`common/vector/VectorLayout.java:48`) is the execution bound.
- **Types.** `LogicalType` already models `StructTypeInfo` (STRUCT, UNION, NODE, REL), MAP as a LIST of `STRUCT(KEY, VALUE)`, and UNION with a leading `tag UINT16` (`common/types/LogicalType.java:39-45, 159-176`). `CatalogReader.readType` decodes all of them.
- **Admission.** `common/types/TypeAdmission.firstRejected` (lines 58-93) walks only LIST/ARRAY; any `StructTypeInfo`, and a MAP, is rejected (lines 63, 84-86). `binder/QueryBinder.java:390-398` takes the nested key path only for LIST/ARRAY. `ExpressionBinder.java:726-727` rejects node/rel properties of non-admitted nested types.
- **Vectors and shared operations.** `NestedVectors.layoutOf` (lines 44-75) maps MAP to `list(struct(KEY,VALUE))` and UNION to `denseUnion(members)` without the tag. `VectorLayout.denseUnion` is non-nullable by construction (line 257, "no parent validity"). `function/row/NestedValues` covers STRUCT and DENSE_UNION for copy, expansion, hash, equality and compare (lines 38-53, 408-1162). It treats "a union whose active value is null" as null (line 47). `KeyShape.admissible` (lines 90-112) admits STRUCT (≥1 field), UNION and MAP; only BOOL/INT64/DATE/STRING/INTERNAL_ID leaves are orderable.
- **Storage.** `StorageMetadata.ColumnChunkData` has `structChildren` (line 163). `ChunkedNodeGroup.validateStructChildren` (lines 274-307) already checks field count, type and `numValues` at open. `Column.pairing` rejects STRUCT/MAP/UNION (lines 535, 587-589). `Column.open` branches to `ListColumn` for the LIST form (lines 230-247). `ListColumn` (lines 58-190) recurses through `Column.open(..., depth+1)`. Its `STRING_BYTES` scratch (line 76) assumes "at most one string domain per schema" because LIST/ARRAY nesting is linear. A struct with several string fields breaks that assumption.
- **Parser.** `Transformer.java:797-798` rejects struct literals (`UnsupportedSyntax.STRUCT_LITERAL`) and lines 760-761 reject named arguments (`NAMED_ARGUMENT`). `ParsedFunctionExpression` carries no optional-argument names.
- **Binder/functions.**
  - `ExpressionBinder.bindProperty` (lines 675-700) already emits native's `(NODE,REL,STRUCT,ANY)` message. For STRUCT it calls `bindStructExtract` (lines 413-416), which always throws `UnsupportedBuiltin`; so does `bindIdRewrite` (lines 402-407).
  - `FunctionRegistry.listFunctions` (lines 358-490) shows the family/alias registration idiom (`registerAll`), with `SIZE(MAP)` registered `UNIMPLEMENTED` (line 385). The comparison loop (lines 312-345) implements only QUERY types.
  - `ListFunctionBinder.compatible` (lines 409-424) returns false for structs, and `CastRules.tryGetMaxLogicalType` returns null for nested IDs.
- **Kernels.** `function/kernel/ListDefinitions`, `ListKernels`, `ValueAccess` (list ranges only, lines 62-79), `ListWriter` (LIST/FIXED_LIST), `ValueWriter` (already copies STRUCT and DENSE_UNION through `NestedValues.appendRange`, lines 128-164), `ArgumentAccess` and `NestedComparator` (generic over `KeyShape`). `VectorCapability.STRUCTURAL` is documented as LIST/ARRAY only.
- **Export.** `main/client/ArrowExport`: `schema()`/`field()` (lines 181-245) already build struct and dense union (type IDs 0..n-1), and MAP as `+l` of `entries`. `requireExportable` (lines 153-168) rejects every non-LIST/ARRAY nested type at prepare (`Connection.java:127, 151`). `NestedArrowVectors` handles STRUCT/DENSE_UNION. `ResultCollector.layoutOf` (processor, lines 153-165) covers STRUCT and UNION.
- **Fixtures.** `typed-decl-db` (catalog fixture, `tools/generate-catalog-fixtures.py:922-933`) declares `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)`, `UNION(x INT64, y STRING)` and `STRUCT(a INT64[])[]` over 3 rows, with no scan expectations. `tools/generate-node-scan-fixtures.py` builds `scan-list-db` from a recipe grammar of only `("LIST", c)`/`("ARRAY", c, n)` (line 2657 onward).
- **Python.** `python/tests/test_bridge_nested.py` covers struct/union arrays only through the Java `NestedTestStreams` hook. `test_bridge_lists.py` is the model for SQL-produced nested results.

Native facts, verified at tag `v0.22.1` in the source and with the released `lbug` shell on 2026-11-05:
- **Storage layout.** `StructColumn` has a parent null column and one child column per field (`struct_column.cpp:18-30`). The struct parent has no data pages. `StructChunkData` serializes `struct_children` in field order (`struct_chunk_data.cpp:68-81`).
- **Struct nulls.** Reading a null struct forces its fields null (`setNullFieldsOfNullStructs`, `struct_column.cpp:68-69`). UNION is excluded (`nullsCoverFields`, `value_vector.cpp:505-508`).
- **MAP and UNION layout.** MAP is a list chunk of a `STRUCT(KEY,VALUE)` chunk. UNION is a struct chunk whose child 0 is the `tag` UINT16.
- **Null union versus null member.** Native distinguishes them: `union_tag(union_value(a := NULL))` is `a`, and `union_value(a := NULL) IS NULL` is false, while a stored null union gives null and true.
- **STRUCT_EXTRACT.** The key must be a STRING literal. Lookup is case-insensitive. Errors are `Invalid struct field name: <k>.` and `Key name for struct/union extract must be STRING literal.`
- **STRUCT_PACK.** Field names come from optional-argument names (the struct literal transforms to them). Errors are `Cannot infer field name for <e>.`, `Found duplicate field <x> in STRUCT.` (case-sensitive) and `Too many fields in STRUCT literal (max 65534, got N)`. ANY arguments are cast to STRING.
- **Named arguments.** For every function, a named argument is an ordinary child plus an optional-argument name and alias (`parsed_function_expression.h:50-53`, `transform_expression.cpp:503-548`). `size(x := [1])` returns 1.
- **MAP.** `MAP(LIST, LIST)` fails with `Unaligned key list and value list.` when the lengths differ. Duplicate and null keys are accepted because `DISABLE_MAP_KEY_CHECK` defaults to true (`client_config.h:58`).
- **MAP_EXTRACT.** Alias `ELEMENT_AT`. It returns LIST(V) of all matches; `[]` when there are none. A key type other than the map's key type fails at bind with `Runtime exception: Unmatched map key type and extract key type`.
- **MAP_KEYS/MAP_VALUES.** They lose fixed-width nulls: `map_values(map([1,2],[3,NULL]))` is `[3,0]`. String nulls survive.
- **UNION_VALUE.** It takes exactly one argument. The member is named by the argument alias: `union_value(5)` is `UNION( INT64)`.
- **UNION_TAG.** Returns the member name, or null for a null union.
- **UNION_EXTRACT.** It reuses the struct extract bind, so `'tag'` is accepted and returns UINT16. It does not check the active tag: an inactive INT64 member returns `0` even for a null union.
- **Comparison.** All six operators are defined for STRUCT, MAP and UNION. `{a:1} = {b:1}` and `{a:1,b:2} = {b:2,a:1}` are false. A nested null compares equal to null and orders greater. Different type IDs fail with `Type Mismatch: Cannot compare types …`.
- **ORDER BY and MIN.** ORDER BY over nested types fails with `Cannot order by <e>. Order by <T> is not supported.` `min({a:1})` is an argument mismatch.
- **Native casts.** `[{a:1},{b:2}]`, `{a: NULL} = {a: 1}` and `{a:1} = {a:'x'}` resolve through nested casts. The second renders as `CAST(STRUCT_PACK(), STRUCT(a INT64))`.
- **Native crashes.** `struct_extract(NULL, 'a')` and `map(NULL, [1])` segfault the shell. `union_tag(NULL)` raises an internal `Trying to a create a vector with ANY type` error.
- **Arrow.** Native exports STRUCT as `+s`, MAP as `+m` with `entries` struct (`KEY`, `VALUE`; entries and key non-nullable, `arrow_converter.cpp:256-275`) and UNION as `+ud:0..n-1` without the tag and without validity. A null union becomes type 0 pointing at a null member-0 value (`arrow_row_batch.cpp:631-641`). The type ID is chosen as the first member whose type equals the value's type (`:397-410`), so same-typed members export wrongly. A null map key fails with `Cannot convert map with null key to Arrow: {map}` (`:375-386`).

These facts are evidence for the decisions below. The implementer re-captures every value a test pins through the fixture generator or released `liblbug` and commits it to fixture manifests and provenance. The facts above are not a test source.

## Goals / Non-Goals

**Goals:**
- Connect the existing STRUCT, MAP and dense-union foundation to native scans, a precise function tranche, keys and public export.
- Keep complete types, including field names and union members, through every boundary.
- Represent native union nullness exactly.

**Non-Goals:** the proposal's list. Also excluded:
- a zero-copy struct-field reference optimization (native's `referenceVector`); extraction copies through the shared writer;
- new limits in the contract;
- SIMD kernels or benchmark gates.

## Decisions

### D1. Contract authorization and recursive admission

The proposal states the contract update as maintainer-approved. Only the STRUCT, MAP and UNION rows change, from NONE/`02` to QUERY/`112`, and only the Types.java line of `contract.sha256` is regenerated. `Limits`, `NativeFormat`, `SupportStatus`, HUMAN_OWNED and the other rows stay byte-identical. If the reviewer finds no explicit operator approval, task 1.1 stops and escalates before editing (finding F1 of the plan).

`TypeAdmission` becomes one recursive walk over all five nested IDs:
- **Query-admitted:** every descendant is nested or a QUERY leaf.
- **Storage-readable:** QUERY or SCAN leaves.
- The walk skips the union `tag` (a UINT16 leaf, not a member), so the UINT16 SCAN row does not make every UNION scan-only.
- It rejects empty STRUCTs (KeyShape and native grammar both need ≥1 field), unions over `MAX_UNION_MEMBERS`, graph, extension, DECIMAL and RESULT-only (INT128) descendants, and depth over `MAX_NESTING_DEPTH`.

Every call site that tests `isQueryAdmitted` now accepts the new shapes:
- binder properties and functions;
- QueryBinder keys;
- processor `VectorLayouts`;
- `ArrowExport.requireExportable`;
- the list functions of 109, so lists of structs work.

Each of these call sites gets a negative test. ORDER BY and MIN/MAX keep their explicit rejections with native messages, so the parent QUERY row cannot open them.

Alternative: admit STRUCT/MAP/UNION only at top level and keep lists of them out. Rejected: native schemas commonly nest them (`STRUCT(a INT64[])[]` is already in a fixture), and the walk is the same code.

### D2. Union nullness: execution-only parent validity

The 108 dense-union form has no parent validity, and 108's NestedValues treats a null active value as a null union. Native semantics need the distinction (see Context), so this change:
- makes `VectorLayout.denseUnion` nullable, allocating a parent validity bitmap like a struct's;
- keeps the invariant that a null union row references a null member-0 value (tag 0, a null appended to member 0).

Export therefore still publishes type IDs, offsets and member children with no validity buffer and no copy, matching native's Arrow output. NestedValues reads union nullness from the parent bit:
- **Hash:** a null union is `HASH_NULL`. A valid union hashes as native `STRUCT(tag, members)` with inactive members `HASH_NULL` and the active value's own hash or `HASH_NULL`.
- **Equality and ordering:** compare the tag first, then the active value, with nested-null rules.
- **Copy, expansion and IPC:** carry the parent bitmap.

`NestedArrowVectors` (IPC and export) stays validity-free for unions. Writing a null union always goes through one helper that appends the member-0 null, so the invariant cannot be skipped.

Alternative A: keep union null as an active-value null. Rejected: `union_tag`, `IS NULL` semantics and grouping would differ from native. Alternative B: execute unions in native's sparse STRUCT(tag, members) form and convert at export. Rejected: export would copy, and 108's dense form, keys and IPC would be duplicated.

### D3. Storage readers

Add a storage-local `StructColumn` next to `ListColumn`, opened by `Column.open` for the STRUCT form (STRUCT and UNION physical types). MAP keeps the LIST path, whose element is a `StructColumn` of KEY/VALUE. `Column.pairing`/`layoutOf` gain the STRUCT and DENSE_UNION forms; `NodeTable.scanVectorLayouts` already delegates.

- **STRUCT.** Decode the parent null chunk (inverted once into Arrow polarity). For each field, decode the field column for the same selected rows into the field child, which follows the parent row window. Then clear the validity of every field at null parents, recursively for nested struct fields, as `setNullFieldsOfNullStructs` does. Null fields of a valid struct stay field nulls. No field value under a null parent is exposed. A list or union below such a field keeps whatever it decoded, but the field is null.
- **UNION.**
  1. Decode the parent nulls and the `tag` child for the selected rows into reusable scratch.
  2. Validate every non-null row's tag against the member count before any payload write (deterministic invalid-format diagnostic naming table, group, column, child path `tag` and row).
  3. Build per-member row positions in row order, then decode each member column only at its active rows, through the existing gather path, into its member child.
  4. Write type IDs and offsets; null rows take tag 0 and a member-0 null.
- **Validation before copying.** `ListColumn`'s whole-morsel validation and string-byte preflight walk the full nested plan, including struct fields and union members. Union member decode is selective (gather), so the preflight counts only active rows.
- **String domains.** Every string leaf in the plan checks its own output domain against its int32 UTF-8 offset limit before any write. The preflight byte total may stay combined across leaves, a conservative limit that can only fail earlier (narrowed in review round 6). Per-leaf totals remain an optional refinement.
- **Shared rules.** Cancellation checks, governed growth, scratch reuse and copy accounting follow the 109 list rules (I8 of 109), and apply per node, not per value.
- **Relationship scans** are not a new surface.

Alternative: decode every union member for every row and compact. Rejected: it reads inactive payload and copies twice.

### D4. Parser and named arguments

Transform `iC_StructLiteral` to `STRUCT_PACK` with one child per field. Each field is named by its symbolic name (backtick-unescaped) or by its unescaped string literal. Raw name and span follow native.

Add an optional-argument-name list to `ParsedFunctionExpression`, parallel to a prefix of the children, as native's `addOptionalParams` does. Named function parameters become children with that name. Native also sets the child's alias, which affects rendered names. Remove `UnsupportedSyntax.STRUCT_LITERAL` and `NAMED_ARGUMENT`, and their corpus entries and support scopes, in the same change. Other functions bind named children as positional (native ignores the names there). The pinned grammar has no map literal; nothing is added.

### D5. Binder and function tranche

- **Field access.** `bindStructExtract` becomes real. Property access on a STRUCT expression and `STRUCT_EXTRACT`/`UNION_EXTRACT` require a STRING literal key and do a case-insensitive field lookup, with native errors. The result is the field's complete type. `UNION_EXTRACT(u, 'tag')` resolves to UINT16 and then fails admission with the unsupported-types diagnostic. `id(x)` over a non-pattern STRUCT now binds through the same path.
- **Registry.** Register the families in `FunctionRegistry` with native overload order and aliases: `STRUCT_PACK`, `STRUCT_EXTRACT`, `MAP`, `MAP_EXTRACT`/`ELEMENT_AT`, `MAP_KEYS`, `MAP_VALUES`, `SIZE`/`CARDINALITY` over MAP (replacing the UNIMPLEMENTED placeholder), `UNION_VALUE`, `UNION_TAG` and `UNION_EXTRACT`. Add a nested-function binder next to `ListFunctionBinder` (or extend it) that implements each native bind function: field-name rules, ANY→STRING for untyped NULL fields of STRUCT_PACK/UNION_VALUE, MAP's child resolution, and MAP_EXTRACT's exact key-type check failing at prepare with the native `Runtime exception:` text.
- **Casts.** Where native resolves a nested argument through a runtime cast (struct-to-struct, nested-to-STRING, list children of differing struct shapes), binding fails with the existing unsupported-cast diagnostic (as 109 I5).
- **Untyped NULL.** Where native crashes or reports an internal error for an untyped NULL argument (Context), binding fails deterministically with the stable unsupported diagnostic. Each case is recorded in the binder corpus, with the native outcome captured through `liblbug`.
- **Constant folding.** Struct and map constants fold through the 109 `ConstantEvaluator` path (I2), like list constants.
- **Comparisons.** The six comparisons over STRUCT/MAP/UNION are admitted through `KeyShape` and `NestedComparator`. Mismatched type IDs fail with native's type-mismatch message. Struct comparisons whose field types agree but whose names differ bind, and compare unequal because names are compared, as native does. The implementer pins `<` over differently named structs with `liblbug` and follows it.
- **Keys.** GROUP BY, DISTINCT, COUNT and COUNT(DISTINCT) use the complete `KeyShape`. ORDER BY keys fail with native's message; MIN/MAX fail with native's argument mismatch.

### D6. Kernels: one definition per operation

Extend `ValueAccess` with bounded struct-field access, union tag/offset/member access and parent validity. Extend the output side with a struct writer (or `ValueWriter` entry points) able to append a struct row from per-field sources and a union row with a tag. Definitions live in a new `function.kernel.NestedDefinitions` (or alongside `ListDefinitions`), each one statement over shared helpers that compose `NestedValues`:
- `STRUCT_PACK` (variable arity via `ArgumentAccess`; `NullRule.NEVER_NULL`; fields keep nulls);
- `STRUCT_EXTRACT` and `UNION_EXTRACT` (copy the field or active member through `ValueWriter`; null for a null parent or an inactive member);
- `MAP` (`ErrorBehavior.RUNTIME` for unaligned lists; null if either list is null);
- `MAP_EXTRACT` (key equality through the scalar comparison definitions or `NestedComparator` for nested keys);
- `MAP_KEYS`, `MAP_VALUES` and map `SIZE`;
- `UNION_VALUE` (valid union over a null argument);
- `UNION_TAG` (writes the member name bytes from a typed constant slot, never interpolated);
- the six comparisons through `NestedComparator`.

Descriptors carry `VectorCapability.STRUCTURAL` (its doc widened to nested types). Each names its specific fusion boundary, so `StageIRBuilder` lowers it to an UNSUPPORTED node with that reason while other regions compile. Body extraction, type checking, the body fingerprint, descriptor version pins and the independent row reference evaluator are extended for the new ABI. Field names and union members are resolved per evaluator (I18), so no generated class or cache key depends on them. No handwritten batch loop is added.

### D7. Recorded divergences from native

Semantic correctness (priority 1) wins over four native defects that lose information. Each divergence is pinned by a test that names the native output:
1. `MAP_KEYS`/`MAP_VALUES` keep fixed-width nulls (native writes 0).
2. `UNION_EXTRACT` of an inactive member, or of a null union, is null (native returns stored inactive bytes, 0 for INT64). Ladybug4j's dense form does not hold inactive values.
3. Export uses each row's stored tag as the Arrow type ID (native picks the first member of equal type).
4. `MAP_EXTRACT` never matches a null key (native compares the zeroed bytes under the null, so `map_extract(map([NULL, 1], [5, 6]), 0)` is `[5]`). Added by the maintainer on 2026-11-05 (I22): query results do not copy native's behaviour here.

Each divergence is also stated in the corresponding support scope. Native crashes (D5) are deterministic unsupported failures, not divergences.

### D8. Export

- **Mapping.** `ArrowExport.mapping`/`requireExportable` accept admitted STRUCT/MAP/UNION shapes.
- **MAP.** MAP switches from `+l` to `+m`: a `MapType` field with a non-nullable `entries` struct, a non-nullable `KEY` and a nullable `VALUE`, over the same offsets and child buffers, still zero-copy.
- **Null keys.** Native rejects null keys at conversion. Batch production checks each exported map's KEY validity word-at-a-time. A null key fails that `get_next` through the stream error path with native's message, rendering the map in native value format (`{k=v, …}`, with nulls as empty) only on the failure path. Earlier batches stay valid, and every retain taken for the failed batch is rolled back.
- **UNION.** UNION exports type IDs, offsets and members with no validity, relying on the D2 invariant.
- **Metadata.** Public QueryResult metadata carries complete types.
- **Python.** Stress tests run actual SQL queries through the bridge.

### D9. Evidence

- **Fixtures.** Extend `tools/generate-node-scan-fixtures.py` with a dedicated `scan-struct-db` (recipe grammar gains STRUCT, MAP and UNION), generated with the released `v0.22.1` Linux x86-64 oracle. Record URL, SHA-256, reported version, commands and database hashes in `node-scan-manifest.json`, and native format facts in `fixtures/native-v49/provenance/struct-columns-wire-facts.md`. Coverage includes:
  - null structs (and a derived file with non-null field bytes under a null parent if native writes none);
  - null fields, nested structs, `STRUCT(a INT64[])[]` and other lists of structs;
  - `MAP(STRING, INT64)` with null, empty, null-valued and duplicate-key entries, created with the native key check off by default;
  - `MAP(INT64, STRING[])`;
  - `UNION(x INT64, y STRING)` with every member, null unions and null member values;
  - `UNION(a INT64, b INT64)` rows with tag 1;
  - several string fields per struct, and rows crossing segment and group boundaries.
- **Derived malformed files.** Union tag out of range; struct field count or type mismatch (the existing open check); map size greater than end.
- **Semantic tests** use in-memory sources and hand-derived expectations from the pinned source. `liblbug` answers exact-message questions. No `check` test runs native code.
- **Allocation tests.** Add ThreadMXBean tests for scans, kernels and export.

No performance claim and no new SIMD kernel, so no benchmark gate or kernel decision record.

## Risks / Trade-offs

- [Parent QUERY rows over-admit] → one recursive admission with negative tests at every call site; ORDER BY and MIN/MAX keep explicit rejections.
- [Union validity changes 108 semantics in shared code] → the null-row invariant has a single writer helper; hash-table, sort-payload, IPC and export tests over nested unions are rerun and extended.
- [Several string leaves break list-scan scratch] → per-leaf string domains with their own preflight; a struct of three string fields inside a list is a fixture case.
- [Divergences surprise users who compare with native] → each one is pinned by a test, stated in support scopes, and limited to cases where native loses information.
- [Map null-key check adds per-batch export work] → word-at-a-time validity scan over KEY only, no allocation; covered by the export allocation test.
- [Named-argument support changes rendered names of existing functions] → the parser corpus and binder name tests cover `size(x := [1])` against the native name `SIZE(x)`.

## Implementation notes

Numbered as in change 109. Round 1 implemented tasks 2.1, 2.2 and 4.1; the later
rounds below implement the rest, after the contract approval of finding F1.

- **I1. `denseUnion` has no nullable parameter; it is always nullable.** The
  invariant "every dense union carries an execution-only parent validity bitmap"
  belongs to the form, not to a caller choice, so `VectorLayout.denseUnion` sets
  `nullable` to true itself. Every generic validity path (allocation, adoption,
  reset, slice, growth, tail clearing) then applies unchanged. `NestedPublication`
  still publishes no validity slot for a union (D2/D8), so the Arrow boundary
  remains validity-free.
- **I2. Null union rows are exempt from per-member offset ordering.** Dense-union
  validation required every row's member offset to increase within its member.
  A null row references an appended member-zero null, whose offset need not follow
  member zero's non-null rows, so only non-null rows now participate in the
  ordering check; every row, null included, still has its type ID and offset
  bounds-checked. Without this, the D2 null-row invariant would make ordinary
  batches unviewable.
- **I3. Union nullness is read from the parent bitmap everywhere it was inferred
  from the active member.** `VectorView.mayHaveNulls`/`isValid` and
  `ValueVector.isNull` no longer follow the active member chain, and
  `NestedValues.hash` checks the parent bit before folding `STRUCT(tag, members)`.
  Equality and comparison needed no code change: they already resolve a pair from
  each operand's `isValid`, which now reads the parent bit. `NullTracking` no
  longer needs its `union` flag.
- **I4. The parser records optional-argument names on the function, not as a
  child alias.** Native sets the child expression's alias when it meets a named
  argument. The parser AST deliberately has no expression alias (the projection
  alias lives on `ProjectionItem` so expressions stay immutable), so
  `ParsedFunctionExpression.optionalArgumentNames` stores native's
  `optionalArguments` order and `optionalArgumentName(childIndex)` exposes native's
  index-based consumption. The list-layer binder applies the name to the bound
  child when task 5.2 binds `STRUCT_PACK`/`UNION_VALUE`. The parser oracle fixtures
  were regenerated with the released `v0.22.1` liblbug after removing the two
  corpus entries and the two `UnsupportedSyntax` constants.

## Implementation notes, round 2

- **I5. The contract edit is exactly the D1 row change.** STRUCT, MAP and UNION are
  `QUERY` with provenance `"112"`; `TypesTest` moves them from `NONE` to `QUERY`
  and pins the new provenance; only the `Types.java` line of `contract.sha256`
  changed. No other human-owned file was touched.
- **I6. `TypeAdmission` is one recursive walk with a readable rejection.** It
  checks the structural rules first (depth, empty STRUCT, union member count) and
  then walks `LIST`/`ARRAY`/`STRUCT`/`UNION` children, skipping the union `tag`.
  Leaves are admitted by support class (`QUERY`, plus `SCAN` for storage). The new
  `firstRejectionPath`/`firstStorageRejectionPath` name the offending node and the
  complete containing type, which is what later diagnostics and tests cite.
- **I7. Admission call sites accept the new shapes; `Column.pairing` waits for
  its decoder.** `QueryBinder` treats STRUCT, MAP and UNION like LIST and ARRAY for
  implicit grouping/DISTINCT keys, `VectorLayouts.of` builds any query-admitted
  parameterized type structurally, and `ArrowExport.requireExportable` accepts a
  query-admitted nested shape (MAP still exports as a list of entries until task
  7.1). `Column.pairing` is deliberately untouched: there is no `StructColumn`
  decoder yet (task 3.2), so accepting a STRUCT or UNION column would fail at open
  instead of at the deterministic no-decodable-body diagnostic.
- **I8. Named arguments carry both native facts.** `ParsedFunctionExpression` keeps
  the index-based `optionalArgumentNames` and a parallel per-child alias list
  (empty string for "no alias", with `childAlias(int)` returning `null`). The
  transformer sets the alias only for a named function parameter, not for a struct
  literal field, matching native's two transforms. The binder applies the aliases
  when task 5.2 binds `STRUCT_PACK`/`UNION_VALUE`.

## Implementation notes, round 2 (continued)

- **I9. Admission is live, so two capability gaps need explicit guards until their
  tasks land.** The support rows made STRUCT, MAP and UNION `QUERY`, which flips
  every `support() == QUERY` branch. (a) The six comparisons and the aggregate
  overloads over those IDs are registered but `FunctionRegistry.comparison` keeps
  them `UNIMPLEMENTED` (with `SCALAR_ONLY`) until tasks 5.4/6.3 supply their
  kernels, so they still fail with `LBJ-binder-unsupported-types`; `COUNT` is
  implemented and has a `COUNT[STRUCT]` descriptor (a UNION's physical type is
  STRUCT and a MAP's is LIST). (b) `Column.pairing` refuses a nested plan that
  holds a STRUCT, MAP or UNION with the deterministic no-decodable-body
  diagnostic, so a scan still fails at open before any page read until tasks
  3.2/3.3 add the decoders. Both are visible gaps for this change, not silent
  fallbacks.
- **I10. Generate-file updates.** The registry version moves to
  `ladybug4j-functions-v0.22.1-change112` with its pinned fingerprint and the
  `COUNT[STRUCT]` kernel pin; the 30 benchmark binder goldens change only in that
  version line; `support-matrix.json` and `build-manifest.json` are regenerated.

## Implementation notes, round 3

- **I11. `scan-struct-db` is built from single-row CREATE statements.** The v0.22.1
  shell truncates an input line at 4096 bytes, and a multi-row CREATE holding
  several `MAP` literals mis-binds their type-changeable list arguments (for
  example `LIST_CREATION(strings) has data type STRING[] but expected INT64[]`),
  so the recipe emits one `< 3800`-byte CREATE per row. `MAP(INT64, STRING[])`
  values avoid null members for the same native MAP bind limitation; the other
  D9 shapes (null parents, null fields, null union members, duplicate keys,
  same-typed union tag 1, several string fields, list/array of struct) are
  present. Both quirks are recorded in the manifest recipe text.
- **I12. Struct/union decode follows D3 through the existing Column API.**
  `StructColumn` opens each segment's row-aligned field chunks (and a union's
  `UINT16` tag through the ordinary integer codec), decodes parent nulls into the
  output validity, then fields or only a union's active member rows, and clears
  field validity under null parents with type-generic placeholder rows. Union
  tags are validated before any payload write. `Column.pairing` now pairs STRUCT
  and UNION as `ValueForm.STRUCT` and MAP through the list path; the temporary
  `holdsUndecodedNested` guard and the `ColumnTypeSupportTest` exclusion are
  removed, and `ParameterizedTypeFixtureTest` checks the nested layouts instead
  of expecting refusal. `scan-struct-db`'s committed expected values are compared
  row by row, including a semi-masked gather.

## Implementation notes, round 4

- **I13. Native-side value evidence and test-time negatives for `scan-struct-db`.**
  The fixture now commits one native CSV capture per column plus `union_tag` for
  the union columns, and `StructScanFixtureTest` renders the decoded values the
  way native renders them (`{field: value, ...}`, `[e1,e2]`, `{k=v, ...}`, a union
  as its active member value) and compares all 3000 rows against those captures,
  so the values are pinned against native output and not only against the
  generator's own decode. Because the shell line limit and native's MAP bind
  prevent a multi-row CREATE with several MAP literals, the recipe still emits
  one row per statement (I11).
- **I14. The corrupt-tag, map-size and null-parent cases are recorded test-time
  mutations.** `scan-struct-db` records three `appliedAtTestTime` negatives: an
  out-of-range tag on the three-member `u3` union, a map size beyond its end, and
  a parent-null bit set over native-written field bytes (native wrote none under
  its own null parents, so this case is derived). The storage test copies the
  pristine database, verifies the recorded original bytes, applies the
  replacement, and asserts the deterministic failure or the masked null row with
  zero outstanding pins; `--check` re-verifies the offsets against the pristine
  bytes. Union preflight now counts only active member rows.

## Implementation notes, round 5

- **I15. Task 3.5 closes with two scan tests.** `StructScanMemoryTest` adds an interrupt at the
  fifth child batch of `mp`'s first morsel (3429 entries in six preflight and payload batches,
  split by segment) and a 64 KiB governor that admits the `mp` or `strs` output chunk but denies
  its entry or string-byte growth; both publish no row and return every byte and pin. The
  `StorageContracts.NODE_TABLE` scope now states the per-leaf UTF-8 check, governed nested growth,
  the schema-shell allowance, and cancellation between fields, members, and child batches.
- **I16. Native comparison semantics, pinned with `liblbug`.** Native `LogicalType` equality
  ignores struct field names (`StructField::operator==` compares types), so `{a: 1} = {b: 1}`
  binds without a cast; `Equals` then compares values and fails on different names, while
  `GreaterThan` compares values only, and `<`, `<=`, `>=` compose them (`<` is `!(GT || EQ)`), so
  `{a: 1} < {b: 1}` and `{a: 1} <= {b: 1}` are true and `{a: 1} >= {b: 1}` is false. Ladybug4j
  binds these comparisons when two struct or union types differ only in their own names
  (`NestedComparator.namesDiffer`, the right operand read through `VectorView.renamed`). Names
  that differ below the top level (`[{a: 1}] = [{b: 1}]`, a renamed key of `MAP_EXTRACT`) make
  native's result depend on which nested values are non-null, so those bind to the stable
  unsupported-types diagnostic; the maintainer confirmed this strict narrowing on 2026-11-05, and
  the binder spec delta states it. A value relabeled to differently named fields
  (`[{a: 1}, {b: 2}]`) is the unsupported-cast diagnostic, as the binder delta requires. Two
  different unions fail at bind with native's `Conversion exception: Union casting is not
  supported`, which `CastRules.tryGetMaxLogicalType` raises.
- **I17. One copy primitive for the new writers.** `NestedValues.writeChildRange` copies a source
  range into one child subtree of a struct or dense-union node (`expandFrom` became a bounded
  `expandRange`), and `StructWriter` (`STRUCT_PACK`), `UnionWriter` (`UNION_VALUE`), and
  `ListWriter.appendEntries` (`MAP`) use it; null and skipped rows go through the shared
  placeholder path, so a null union always references a null member-zero value. A typed-null
  nested literal (`NULL` cast to a struct, map, or union type) is written the same way.
- **I18. Extraction keys are bound per evaluator.** `STRUCT_EXTRACT` and `UNION_EXTRACT` keep
  their literal key as a STRING operand; `StructuralContext` resolves the field once through
  `NestedFields`, the same lookup the binder uses (utf8proc-style per-code-point upper case, first
  field wins), and selects it on the operand's `ValueAccess`. The definitions receive the key bytes
  but do not read them. `UNION_TAG` writes member names from one constant heap segment built from
  the operand layout. No generated class or stage cache entry depends on field names or members
  (`NestedKernelSpecializationTest`); structural kernels lower to unsupported nodes in fused
  stages, each with its own reason (`READS_MAP` was added for the map readers).
- **I19. Named arguments set the child alias for every function**, as native's transformer does,
  so `size(x := [1])` renders `SIZE(x)` and `union_value(n := 2)` names its member `n`. An empty
  alias names a member `""` (`union_value(5)` is `UNION( INT64)`), so `VectorLayout` now accepts
  an empty child name; null and duplicate names still fail.
- **I20. Untyped NULL arguments are recorded native failures.** The binder corpus gains the
  `native-failure: crash | internal-error` field for `unsupported` entries: the generator records
  a worker killed by a signal (`struct_extract(NULL, 'a')`, `map(NULL, [1])`, `map_extract(NULL,
  1)`, `element_at(NULL, 1)`, `map_keys(NULL)`, `map_values(NULL)`, `union_extract(NULL, 'a')`)
  or native's internal `Runtime exception` (`union_tag(NULL)`), and Ladybug4j reports the stable
  unsupported-types diagnostic. `union_value(NULL)` and `struct_pack(a := NULL)` bind as native
  does, with a STRING member or field. `STRUCT_EXTRACT` over `NODE`/`REL` values stays registered
  unimplemented, and a property of an untyped `NULL` stays the unsupported-builtin diagnostic
  (native binds it to an `ANY` variable).
- **I21. MAP exports as `+m` with a null-key batch check.** `LiveSource` precomputes each
  column's map key node positions from its complete type; per batch it reads only those published
  nodes' null counts, already counted word at a time at publication. A null key renders the
  offending map with `NativeValueText` (failure path only) and fails `get_next` with the new
  client code `LBJ-client-arrow-conversion` and native's text; the batch's retains roll back
  through the existing failed-batch path.
- **I22. A fourth divergence, approved.** Native `MapExtract` compares raw key values without
  a null check, so a null key matches the zero value (`map_extract(map([NULL, 1], [5, 6]), 0)` is
  `[5]` natively). Ladybug4j never matches a null key, because the bytes under a null are not
  defined in its storage; `StructMapUnionQueriesTest` pins it with native's output. The maintainer
  decided on 2026-11-05 not to copy native here; it is D7 item 4, stated in the expression spec
  delta and the evaluator support scope.
- **I23. Tier and reference evidence.** `NestedDifferentialTest` runs 25 struct, map, and union
  expressions over random in-memory tables with null parents, fields, keys, values, and members,
  under all, sparse, and dense selections and flat constants, in the interpreted, eager, and
  adaptive tiers against the row reference evaluator (`ListReference` now also calls
  `NestedDefinitions`). `StructMapUnionCodegenModesTest` checks tier agreement on the benchmark
  fixture and each structural fusion boundary next to a compiled INT64 region.

## Implementation notes, round 6 (verification fixes)

- **I24. A table struct or union column preflights its whole selection.** Verification found that
  a top-level union validated its tags one contiguous run at a time, so with a semi-mask or a
  segment boundary the earlier runs' members were written before a later run's invalid tag was
  found. `StructColumn` now preflights every run of the selection when its plan holds a union, a
  list or a string (`Column.preflights()` reports that for struct bodies), then checks every string
  leaf's UTF-8 domain, and only then writes, as a top-level `ListColumn` already did. Nested
  struct columns are still preflighted by their table column. `StructScanFixtureTest` re-scans the
  corrupt-tag derivative with one-row runs and asserts no member value of the failed morsel is
  written; `StructScanMemoryTest` checks a struct of strings past the lowered UTF-8 limit.
- **I25. The property diagnostic names the rejected path.** A stored property whose type fails
  admission now reports `TypeAdmission.firstRejectionPath`, so a 129-member union names its member
  count, as the contract delta's "Union member limit" scenario requires.
- **I26. Unreachable admission sites.** Of the task 1.3 call sites, the aggregate-child check and
  the grouping/DISTINCT key check cannot be reached on their own: every child they see was
  admitted where it was bound, and a graph-typed operand fails earlier at its function's child
  check (`NestedBindingTest.nestedOperandsOfAGraphTypeFailAtTheirFunctionsChildCheck`). They stay
  as defensive checks without a separate negative test.
