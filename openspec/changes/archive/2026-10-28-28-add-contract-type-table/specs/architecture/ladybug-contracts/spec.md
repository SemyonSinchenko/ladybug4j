# Spec Delta

## ADDED Requirements

### Requirement: Type support read from the contract table
Every decision whether Ladybug4j supports a logical type SHALL read the support class of that type's row in the contract logical type table. No module SHALL keep its own set, switch, or range of supported or known type codes. The binder SHALL accept an operation over a type only when the class is `QUERY`, and the column decoder SHALL decode a column only when the class is `SCAN` or `QUERY`.

#### Scenario: Binder rejects a type the table does not mark QUERY
- **WHEN** a query compares, projects, or calls a function over a `TIMESTAMP` property, whose class is `CATALOG`
- **THEN** binding fails with the stable `LBJ-binder-unsupported-types` diagnostic, with the same text as before this change

#### Scenario: Column decoder agrees with the table
- **WHEN** a column layout is requested for a catalog column of each logical type
- **THEN** a layout is returned for exactly the types whose class is `SCAN` or `QUERY`, and every other type fails with the same unsupported-feature diagnostic as before this change

#### Scenario: No second type vocabulary
- **WHEN** every definition site of the per-type rows (`TYPE-<logical type>`, `TYPE-PHYS-*`, `TYPE-WIDTH-*`) and of `TYPE-SUPPORT-EXPRESSION` and `TYPE-SUPPORT-VECTOR-LAYOUT` in change 25's `data/contract-facts.tsv` is inspected after this change
- **THEN** each site is deleted or reads the contract tables
- **AND** the only remaining width literals are native on-disk widths that differ from the table width, such as the 8-byte stored `INTERNAL_ID` offset, which stay next to their decoder and fixture tests

## MODIFIED Requirements

### Requirement: Stable identifiers and native numeric encodings
Internal identifiers, enums, and type descriptors SHALL use stable explicit names or codes independent of Java enum ordinals and Arrow type ordinals. Native logical and physical type codes SHALL live in the contract type tables. Every other native numeric encoding SHALL live in a dedicated compatibility package. Every encoding introduced in either place SHALL be covered by a fixture or property test. Unknown native encodings MUST NOT be guessed.

#### Scenario: Ordinal-independent identity
- **WHEN** Java enum declaration order changes or an Arrow ordinal shifts
- **THEN** no internal identifier, serialized metadata value, diagnostic value, or native encoding changes

#### Scenario: Encoding round trip
- **WHEN** a compatibility-package or contract-table encoding is applied to and reversed from its documented native representation
- **THEN** the round trip matches the recorded `v0.21.1` fixture exactly

### Requirement: Generated support matrix in CLI and version output
The launcher and version output SHALL include a deterministically generated support matrix derived from the complete code registry and the contract logical type table, so compatibility claims do not depend on hand-maintained prose.

#### Scenario: Version output reports the matrix
- **WHEN** CLI version or support-matrix output is produced
- **THEN** it lists every registered contract area, status, supported scope, and diagnostic identifier in deterministic order
- **AND** the build manifest contains the same generated matrix

#### Scenario: Type rows come from the contract table
- **WHEN** the support matrix is generated
- **THEN** it contains one type row per logical type table row, ordered by native code, with the type's name, native code, physical type, width, alignment, Arrow format, support class, status, and provenance change
- **AND** changing a row of the table changes the generated type row, and the committed `support-matrix.json` check fails until the matrix is regenerated
