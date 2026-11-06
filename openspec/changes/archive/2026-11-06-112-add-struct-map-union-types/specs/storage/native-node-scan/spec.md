# Spec Delta

## MODIFIED Requirements

### Requirement: Native list and array columns decode
Scans SHALL decode LIST and ARRAY recursively over currently decodable scalar leaves and LIST, ARRAY, STRUCT, MAP and UNION children. Native size, end-offset, null and child columns SHALL determine values, independently per segment. Output SHALL use canonical Arrow list or fixed-size-list storage, preserve parent selection and validity, and apply existing visibility, codec and copy-accounting rules.

#### Scenario: Null empty and nested values
- **WHEN** native fixtures containing null parents, empty lists, null elements, nested lists and arrays are scanned
- **THEN** every selected row and descendant equals the captured native value and null is distinct from an empty list

#### Scenario: Selection and segment boundaries
- **WHEN** a scan crosses native segments or groups with visibility filtering and ALL, INDEXED or BITMASK selections
- **THEN** each selected parent resolves through its own segment's children in row order with no hidden parent compaction beyond the scan's existing visibility contract

#### Scenario: List of structs
- **WHEN** a native `STRUCT(a INT64[])[]` or `MAP(STRING, INT64)[]` column is scanned
- **THEN** every element struct, map entry and inner list equals the captured native value, through the same range validation as other list elements

## ADDED Requirements

### Requirement: Native struct columns decode
Scans SHALL decode a STRUCT column from its parent null chunk and one child column per declared field, in field order, recursively. A struct row the native null chunk marks null SHALL be null with every field null, whatever the field chunks hold, as native `v0.22.1` reads it. Field values of selected valid rows SHALL equal the native values.

#### Scenario: Null struct over stored field values
- **WHEN** a fixture row, native-written or deterministically derived when native writes none, has a null struct parent and its field chunks hold non-null bytes for that row
- **THEN** the scanned struct is null and each field reads as null

#### Scenario: Several variable-width fields
- **WHEN** `STRUCT(a STRING, b STRING[], c STRUCT(d STRING))` is scanned across segments with selections
- **THEN** every string leaf equals the native value and each string leaf keeps its own validated offset domain

### Requirement: Native map columns decode
Scans SHALL decode a MAP column as its native LIST of `STRUCT(KEY, VALUE)` entries, with the list range rules of LIST columns. Entry order, duplicate keys and null keys or values that native stored SHALL be preserved.

#### Scenario: Map values
- **WHEN** a native `MAP(STRING, INT64)` fixture with null maps, empty maps, null values and repeated keys is scanned
- **THEN** each map's entries equal the captured native entries in stored order, and a null map is distinct from an empty map

### Requirement: Native union columns decode
Scans SHALL read a UNION column's parent null chunk, its UINT16 `tag` child and its member children, and emit a dense union. A valid row SHALL reference its tag's member value at that row; a null row SHALL be null and reference a null member-zero value. Inactive member values SHALL be ignored.

#### Scenario: Union values and nulls
- **WHEN** a native `UNION(x INT64, y STRING)` fixture with null unions, valid unions holding a null member value, and rows of both members is scanned with ALL, INDEXED and BITMASK selections
- **THEN** each row's tag, nullness and active value equal the captured native result, and member children hold only referenced values in row order

#### Scenario: Members of the same type
- **WHEN** a native `UNION(a INT64, b INT64)` fixture whose rows store tag 1 is scanned
- **THEN** the rows keep tag 1 and member `b`

### Requirement: Union tags validate before copying
Before copying a morsel, scans SHALL validate every referenced non-null union tag against the declared member count. An out-of-range tag SHALL fail the whole morsel deterministically before any row is published.

#### Scenario: Corrupt tag in a later row
- **WHEN** a derived fixture stores tag 2 for `UNION(x INT64, y STRING)` in a late row of a morsel
- **THEN** the scan fails with an invalid-format diagnostic naming table, column, child path `tag` and row, no row of the morsel is published, and no pins remain

### Requirement: Struct, map and union scan memory bounds
Scans of STRUCT, MAP and UNION columns, and of lists containing them, SHALL reserve data-sized scratch and descendants through the database budget, reuse warmed capacity, and allocate no object per row, field, entry or member value and no heap array or native buffer per stable-capacity batch. Failures SHALL release all scratch and pins.

#### Scenario: Allocation depends on schema not values
- **WHEN** ThreadMXBean measures warmed scans of struct, map and union columns with independently varied row and entry counts inside reserved capacity
- **THEN** allocation stays within a documented schema-sized shell allowance, no new native allocation occurs, and all memory returns on close

#### Scenario: Denial during descendant growth
- **WHEN** memory growth is denied while a map or struct-of-string column is decoded
- **THEN** a managed memory error occurs, no partial morsel escapes, and memory and pin counts return to baseline

### Requirement: Struct, map and union fixture provenance
Committed STRUCT, MAP and UNION scan fixtures SHALL record the pinned release asset URL and SHA-256, platform, reproducible generator, database hashes and native expected values. Coverage SHALL include null parents over stored field bytes, null fields, nested structs, lists of structs, maps with null and repeated keys, unions of every member with nulls, same-typed union members, and segment boundaries, with deterministic malformed derivatives. Tests SHALL not run native binaries.

#### Scenario: Clean clone verification
- **WHEN** fixture verification runs from a clean clone without an oracle executable
- **THEN** every required case has verified manifest evidence and struct, map and union scan tests pass without invoking native code
