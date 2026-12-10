## REMOVED Requirements

### Requirement: String operation boundaries
**Reason**: Change 156.2 implements the last native string functions that this requirement kept as placeholders, so its placeholder scenario no longer has a subject.
**Migration**: "String operation scope" keeps the byte-kernel and `String`-creation rules.

## ADDED Requirements

### Requirement: String operation scope
Equality and containment SHALL use the byte kernels for every UTF-8 value, ASCII or not, where byte semantics equal native semantics. Every native `v0.22.1` string function SHALL be implemented, by the requirements "String functions", "Grapheme string functions", "Regex functions" and "Concatenation, split and distance functions". `java.lang.String` creation SHALL occur only at parser constants requiring semantic conversion, error construction, API result rows, TUI rendering, and the compilation of a regex pattern whose text differs from the evaluator's previous pattern — never per value in kernel evaluation paths.

#### Scenario: Non-ASCII byte semantics match native
- **WHEN** equality or containment runs over valid non-ASCII UTF-8 values
- **THEN** results match the native oracle byte-level behavior

#### Scenario: Every native string function binds
- **WHEN** each native string function, regex function and alias of the native function-name list is bound over `STRING` arguments
- **THEN** none fails with `LBJ-function-unsupported-builtin`

#### Scenario: String creation stays at boundaries
- **WHEN** a string value flows from storage through predicate evaluation or a string function to a result row
- **THEN** the kernel layers handle bytes only, and `String` objects appear only at the boundary consumers

### Requirement: Concatenation, split and distance functions
The registry SHALL implement native `v0.22.1`'s `CONCAT`, `CONCAT_WS`, `STRING_SPLIT` (aliases `STR_SPLIT`, `STRING_TO_ARRAY`) and `LEVENSHTEIN`, each as one per-value definition that allocates no object per value:
- `CONCAT(s, ...)` takes any number of `STRING` arguments or untyped nulls (another argument type keeps `LBJ-binder-unsupported-casts`, where native casts it), appends the non-null ones in order, and is never null (`concat()` and `concat(NULL)` give the empty string);
- `CONCAT_WS(separator, s, ...)` fails at binding with `Binder exception: concat_ws expects at least two parameters. Got: <n>.` for fewer than two arguments and `Binder exception: concat_ws expects all string parameters. Got: <type>.` for an argument that is neither `STRING` nor an untyped null; it is null exactly when the separator is null, and otherwise joins the non-null arguments after the separator with the separator between two of them;
- `STRING_SPLIT(s, separator)` returns the `LIST(STRING)` of the parts `SPLIT_PART` numbers: empty parts are dropped except the last, so the empty string gives one empty part, and an empty separator splits after every byte but the last; a null argument gives null;
- `LEVENSHTEIN(a, b)` returns the `INT64` edit distance over bytes, the sum of the lengths when either is empty; a null argument gives null.

A constant call SHALL fold at binding through the same definitions.

#### Scenario: Native values
- **WHEN** `concat('a', NULL, 'c')`, `concat()`, `concat_ws(',', 'a', NULL, 'b')`, `concat_ws(NULL, 'a')`, `string_split('a,,b', ',')`, `string_split('a,b,', ',')`, `string_split('abc', '')`, `levenshtein('kitten', 'sitting')` and `levenshtein('é', 'e')` are run
- **THEN** they return `ac`, the empty string, `a,b`, null, `[a, b]`, `[a, b, ]`, `[a, b, c]`, 3 and 2

#### Scenario: CONCAT_WS arguments
- **WHEN** `RETURN concat_ws(',')` and `RETURN concat_ws(',', 1)` are bound
- **THEN** they fail with native's two `concat_ws` binder messages

#### Scenario: Column evaluation
- **WHEN** the four functions run over string columns of several batches with null values, in every codegen mode and with one and four workers
- **THEN** every mode and worker count returns the same native values

#### Scenario: No allocation per value
- **WHEN** the four functions run over batches of growing row counts
- **THEN** the allocated heap per extra row stays within the allocation-budget tolerance
