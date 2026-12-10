## REMOVED Requirements

### Requirement: Non-ASCII routing and String boundaries
**Reason**: Change 156 implements case-changing and code-point string functions, which the requirement failed as unsupported.
**Migration**: Replaced by "String operation boundaries" and "String functions".

## ADDED Requirements

### Requirement: String operation boundaries
Equality and containment SHALL use the byte kernels for every UTF-8 value, ASCII or not, where byte semantics equal native semantics. The string functions of the requirement "String functions" SHALL be implemented; `LEVENSHTEIN`, the variable-arity and list-output functions (`CONCAT`, `CONCAT_WS`, `STRING_SPLIT` and its aliases), the regex functions, and collation SHALL fail with the stable unsupported-feature diagnostic before evaluating. `java.lang.String` creation SHALL occur only at parser constants requiring semantic conversion, error construction, API result rows, and TUI rendering — never in kernel evaluation paths.

#### Scenario: Non-ASCII byte semantics match native
- **WHEN** equality or containment runs over valid non-ASCII UTF-8 values
- **THEN** results match the native oracle byte-level behavior

#### Scenario: Remaining string operations are placeholders
- **WHEN** `RETURN levenshtein('a', 'b')` or `RETURN regexp_matches('abc', 'b')` is bound
- **THEN** it fails with `LBJ-function-unsupported-builtin` before evaluating

#### Scenario: String creation stays at boundaries
- **WHEN** a string value flows from storage through predicate evaluation or a string function to a result row
- **THEN** the kernel layers handle bytes only, and `String` objects appear only at the boundary consumers

### Requirement: String functions
The registry SHALL implement native `v0.22.1`'s `STARTS_WITH` (alias `PREFIX`, and the `STARTS WITH` operator), `ENDS_WITH` (alias `SUFFIX`, and the `ENDS WITH` operator), `LOWER` (aliases `TOLOWER`, `LCASE`), `UPPER` (aliases `TOUPPER`, `UCASE`), `INITCAP`, `TRIM`, `LTRIM`, `RTRIM`, `REPEAT`, `REPLACE`, `LPAD`, `RPAD` and `SPLIT_PART`, each with one per-value definition that writes a computed string into the batch's value writer without a per-value object, and with native's null propagation. The functions SHALL follow these rules:
- prefix and suffix tests compare bytes;
- case mapping maps ASCII as the C locale does and every other code point by native's utf8proc 2.4.0 tables (Unicode 12.1.0), committed as a resource generated from the pinned `third_party/utf8proc`, and fails on invalid UTF-8 with `Runtime exception: Failed calling LOWER: Invalid UTF-8.` (`UPPER` for `UPPER`);
- `INITCAP` lower-cases the string and upper-cases its first code point, writing that code point's encoding whole, and fails on invalid UTF-8 as `LOWER` does;
- the trims remove ASCII whitespace (space and `\t` to `\r`);
- `REPEAT` returns the empty string for a count below one, and fails with `Runtime exception: repeat(): the result would exceed the maximum string size of 4294967295 bytes.` when the result would pass 4,294,967,295 bytes;
- `REPLACE` replaces every non-overlapping occurrence from the left, and returns the input for an empty search string;
- `SPLIT_PART(s, separator, i)` returns part `i` (1-based) of native's split, which drops empty parts except the last and splits after every byte for an empty separator, and the empty string for `i` out of range;
- `LPAD` and `RPAD` cut or pad to the width in code points, repeating the pad by code point, with a negative width as zero; an empty pad never pads; a non-empty pad fails with `Runtime exception: lpad()/rpad(): the result would exceed the maximum string size of 4294967295 bytes.` when native's padded size passes 4,294,967,295 bytes.

A constant call SHALL fold at binding through the same definitions, and a folding failure SHALL fail binding with the function's error.

#### Scenario: Native values
- **WHEN** `RETURN lpad('成績評価', 10, '<')`, `RETURN rpad('Bob', 2, '<')`, `RETURN replace('aaaa', 'aa', 'b')`, `RETURN initcap('hELLO WORLD')` and `RETURN repeat('ab', -1)` are run
- **THEN** they return `<<<<<<成績評価`, `Bo`, `bb`, `Hello world`, and the empty string

#### Scenario: Case mapping of non-ASCII values
- **WHEN** `lower` and `upper` run over `Sóló cón tu párejâ`, and `upper` over `ſⱥ𐐨`, `ß` and `ƛ`
- **THEN** they return `sóló cón tu párejâ`, `SÓLÓ CÓN TU PÁREJÂ`, `SȺ𐐀`, `ẞ` and `ƛ`, as native's utf8proc 2.4.0 tables (Unicode 12.1.0) map them

#### Scenario: Invalid UTF-8
- **WHEN** `lower` evaluates a value holding a truncated two-byte sequence, between two valid values of one batch
- **THEN** it fails with native's `LOWER` message, and the valid values' bytes are unaffected

#### Scenario: Oversized results
- **WHEN** `RETURN repeat('ab', 2147483648)` or `RETURN lpad('hi', 2000000000, '成')` is bound
- **THEN** binding fails with the function's maximum-size message

#### Scenario: Split parts
- **WHEN** `split_part('a,,b', ',', 2)`, `split_part('a,', ',', 2)`, `split_part('Alice', '', 5)` and `split_part('a,b', ',', 0)` run
- **THEN** they return `b`, the empty string, `e`, and the empty string

#### Scenario: Empty pad
- **WHEN** `RETURN lpad('hi', 4294967296, '')` and `RETURN lpad('hello', 2, '')` are run
- **THEN** they return `hi` and `he`

#### Scenario: Column evaluation
- **WHEN** the functions run over a string column of several batches with null values, in every codegen mode and with one and four workers
- **THEN** every mode and worker count returns the same values, and a null input gives a null result

### Requirement: Grapheme string functions
The registry SHALL implement native `v0.22.1`'s `SUBSTR` (alias `SUBSTRING`), `LEFT`, `RIGHT`, `REVERSE` and `ARRAY_EXTRACT` over `STRING`, and the `STRING` overloads of `SIZE` and `LIST_EXTRACT` (alias `LIST_ELEMENT`), counting grapheme clusters as native's `utf8proc_grapheme_callback` segments them with the utf8proc 2.4.0 boundary classes, and taking native's byte path wherever native finds an ASCII prefix:
- `SUBSTR(s, start, length)` is 1-based and returns the empty string for a start below one or past the byte length, or a length below one;
- `LEFT` and `RIGHT` take the first or last clusters, a negative count dropping clusters from the other end;
- `ARRAY_EXTRACT(s, i)` returns the cluster at `i`, the last one past the end, the first one before the start, and the empty string for `i` = 0; `LIST_EXTRACT(s, i)` returns the empty string when `i` passes the byte length, else as `ARRAY_EXTRACT`;
- `SIZE` returns the byte length of an ASCII string and the cluster count otherwise;
- `REVERSE` reverses bytes of an ASCII string and clusters otherwise.
An invalid UTF-8 byte SHALL segment as one cluster of its own.

#### Scenario: Clusters of emoji sequences
- **WHEN** `size`, `left(…, 6)` and `reverse` run over `The 😂😃🧘🏻‍♂️🌍🌦️🍞🚗 movie`
- **THEN** they return 17, `The 😂😃`, and `eivom 🚗🍞🌦️🌍🧘🏻‍♂️😃😂 ehT`, keeping `🧘🏻‍♂️` and `🌦️` whole

#### Scenario: Out-of-range positions
- **WHEN** `substr('abcd', p, 1)` runs for p = -99999, 0, 1, 4, 5 and 10000000, and `substring('hello', 2, 9223372036854775807)`
- **THEN** they return the empty string, the empty string, `a`, `d`, the empty string, the empty string, and `ello`

#### Scenario: Extraction past the ends
- **WHEN** `array_extract('abc', 9)`, `array_extract('abc', -9)`, `array_extract('Roma', 0)` and `list_extract('ab', 3)` run
- **THEN** they return `c`, `a`, the empty string and the empty string
