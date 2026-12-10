## MODIFIED Requirements

### Requirement: String operation boundaries
Equality and containment SHALL use the byte kernels for every UTF-8 value, ASCII or not, where byte semantics equal native semantics. The string functions of the requirements "String functions", "Grapheme string functions" and "Regex functions" SHALL be implemented; `LEVENSHTEIN`, the variable-arity and list-output functions (`CONCAT`, `CONCAT_WS`, `STRING_SPLIT` and its aliases), and collation SHALL fail with the stable unsupported-feature diagnostic before evaluating. `java.lang.String` creation SHALL occur only at parser constants requiring semantic conversion, error construction, API result rows, TUI rendering, and the compilation of a regex pattern whose text differs from the evaluator's previous pattern — never per value in kernel evaluation paths.

#### Scenario: Non-ASCII byte semantics match native
- **WHEN** equality or containment runs over valid non-ASCII UTF-8 values
- **THEN** results match the native oracle byte-level behavior

#### Scenario: Remaining string operations are placeholders
- **WHEN** `RETURN levenshtein('a', 'b')` or `RETURN concat('a', 'b')` is bound
- **THEN** it fails with `LBJ-function-unsupported-builtin` before evaluating

#### Scenario: String creation stays at boundaries
- **WHEN** a string value flows from storage through predicate evaluation or a string function to a result row
- **THEN** the kernel layers handle bytes only, and `String` objects appear only at the boundary consumers

## ADDED Requirements

### Requirement: Regex functions
The registry SHALL implement native `v0.22.1`'s `REGEXP_FULL_MATCH` (and the `=~` operator), `REGEXP_MATCHES`, `REGEXP_REPLACE` with three arguments and with a fourth option argument, `REGEXP_EXTRACT` and `REGEXP_EXTRACT_ALL` with two arguments and with an `INT64` group, and `REGEXP_SPLIT_TO_ARRAY`, over `STRING` arguments, with native's null propagation. Patterns SHALL be compiled by the vendored RE2/J of the `:re2j` module with its default (Perl-like, UTF-8) syntax, which stands for native's RE2; RE2/J's corner-case differences from RE2 are accepted. The functions SHALL follow these rules:
- every pair of backslashes in a pattern is replaced by one backslash before compiling (native's `parseCypherPattern`), except for a `REGEXP_REPLACE` pattern that is not a `STRING` literal, which compiles as given;
- `REGEXP_FULL_MATCH` matches the whole value and `REGEXP_MATCHES` any part of it;
- `REGEXP_REPLACE` replaces the leftmost match, and with the option every match as native RE2's `GlobalReplace` does (an empty match right after the previous match is skipped by one UTF-8 character); in the replacement `\0` to `\9` insert a group and `\\` a backslash; a group above the pattern's group count leaves the value unchanged, and any other backslash sequence leaves the value unchanged for one replacement and ends that match's replacement text for the global form;
- the option SHALL be a `STRING` literal equal to `g`, else binding fails with `Binder exception: <expr> has type <expression type> but LITERAL was expected.`, `Binder exception: <expr> has data type <type> but STRING was expected.` or `Binder exception: regex_replace can only support global replace option: g.`;
- `REGEXP_EXTRACT` returns the group (0 by default) of the leftmost match, and the empty string without a match or for a group that did not participate;
- `REGEXP_EXTRACT_ALL` returns the group of every match from the left, where an empty match advances by one UTF-8 character;
- `REGEXP_SPLIT_TO_ARRAY` returns the non-empty parts between matches, where an empty match advances by one byte;
- a group below zero or above the pattern's group count fails with `Runtime exception: Regex match group index is out of range`;
- a pattern RE2/J rejects never matches and has a group count of -1, so `REGEXP_FULL_MATCH` and `REGEXP_MATCHES` return false, `REGEXP_REPLACE` returns the value, `REGEXP_SPLIT_TO_ARRAY` returns the value as its only part (no part for the empty string), and `REGEXP_EXTRACT` and `REGEXP_EXTRACT_ALL` fail with the group message.

Each function SHALL be one per-value definition over a compiled-pattern cache owned by the evaluator, which recompiles only when the pattern text differs from the previous value's, and SHALL allocate no object per value. A constant call SHALL fold at binding through the same definitions, and a folding failure SHALL fail binding with the function's error.

#### Scenario: Native values
- **WHEN** `REGEXP_FULL_MATCH("peter_n@example.com", ".*\\.com")`, `REGEXP_MATCHES('anabanana', '(an)*')`, `REGEXP_REPLACE('hello', '[lo]', '-')`, `REGEXP_REPLACE('hello', '[lo]', '-', 'g')`, `regexp_extract('hello_world', '([a-z ]+)_?', 1)`, `regexp_extract_all('hello', '()', 1)` and `regexp_split_to_array('hello world! 42?', 'o')` are run
- **THEN** they return true, true, `he-lo`, `he---`, `hello`, six empty strings, and `[hell, w,rld! 42?]`

#### Scenario: Replacement rules
- **WHEN** `regexp_replace('banana', 'a*', '-', 'g')`, `regexp_replace('abc', '(b)', '<\\1>')`, `regexp_replace('abc', 'b', '\\1')` and `regexp_replace('abc', 'b', 'x\\q', 'g')` are run
- **THEN** they return `-b-n-n-`, `a<b>c`, `abc` and `axc`

#### Scenario: Invalid patterns and groups
- **WHEN** `regexp_matches('abc', '(')`, `regexp_replace('abc', '(', 'x')`, `regexp_split_to_array('abc', '(')`, `regexp_extract('abc', '(')` and `regexp_extract('abc', 'b', -1)` are run
- **THEN** the first three return false, `abc` and `[abc]`, and the last two fail with `Runtime exception: Regex match group index is out of range`

#### Scenario: Replace option
- **WHEN** `RETURN REGEXP_REPLACE('this is a team', 'is', '*??', 'l')` is bound
- **THEN** it fails with `Binder exception: regex_replace can only support global replace option: g.`

#### Scenario: Pattern per row
- **WHEN** the six functions and `=~` run over rows whose pattern column changes between rows, in every codegen mode and with one and four workers
- **THEN** every row uses its own pattern and every mode returns native's values

#### Scenario: No allocation per value
- **WHEN** `REGEXP_MATCHES`, `REGEXP_REPLACE` and `REGEXP_EXTRACT_ALL` run with a constant pattern over batches of growing row counts
- **THEN** the allocated heap per extra row stays within the allocation-budget tolerance
