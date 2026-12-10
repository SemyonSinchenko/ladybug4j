# byte-strings Specification

## Purpose

Defines UTF-8 byte-view string semantics for query evaluation: bounded byte views over validated
string storage, immutable UTF-8 query constants, scalar byte-oracle kernels matching native Ladybug
v0.22.1 behavior, and dictionary-aware evaluation that compares each distinct value once.

## Requirements

### Requirement: Byte-view string operands
String kernels SHALL operate on bounded byte views — a retained buffer lease, byte offset, and byte length — taken from validated UTF-8 offset/data buffers or dictionary entries. Kernels MUST NOT own views or decode bytes, MUST read only inside each declared byte range, and MUST NOT allocate a `java.lang.String` per processed row. Access through a closed lease MUST fail deterministically.

#### Scenario: Bounded reads on interior slices
- **WHEN** kernels evaluate values whose byte ranges sit at interior offsets of a larger buffer
- **THEN** results are correct and no access occurs outside any value's declared byte range

#### Scenario: Closed lease fails access
- **WHEN** a kernel is asked to evaluate a view whose lease is closed
- **THEN** the access fails deterministically instead of reading released memory

#### Scenario: Null operand reads no bytes
- **WHEN** a kernel evaluates a null string operand
- **THEN** the null semantics of the kernel are produced without examining the byte range

### Requirement: Columnar string kernel inputs
String kernel entry points for UTF-8 vectors SHALL bind the column data buffer once per morsel and pass each row's validated byte offset and length. Vector row loops SHALL NOT create a separate buffer-view object per row or copy row bytes. Dictionary evaluation MAY use per-entry views, including its documented per-row fallback.

#### Scenario: Whole-column binding
- **WHEN** a predicate evaluates a UTF-8 vector morsel
- **THEN** the kernel path binds the vector data buffer once and passes per-row offsets and lengths, and the row loop creates no buffer-view object per row

#### Scenario: Row bounds remain enforced
- **WHEN** a kernel reads a row through the whole-column binding
- **THEN** it reads only the bytes in that row's declared offset and length

#### Scenario: Sliced and misaligned columns
- **WHEN** the input vector is a slice or its data buffer starts at an unaligned address
- **THEN** the kernel path uses the vector's translated row offsets and keeps every load in range

#### Scenario: Dictionary entries stay per-entry
- **WHEN** a dictionary-backed predicate evaluates readable entries or its documented per-row fallback
- **THEN** readable entries use bounded per-entry views and no dictionary path copies row bytes

### Requirement: Immutable UTF-8 query constants
Query string literals SHALL be encoded exactly once into immutable UTF-8 constant bytes carrying byte length and the precomputed native string hash. The constant pool SHALL reuse one immutable object per distinct literal, and later stages MUST reference constants through typed slots rather than embedding user query text in generated source.

#### Scenario: One encoding per literal
- **WHEN** the same query literal is encoded repeatedly
- **THEN** every encoding yields the same immutable constant object with identical bytes, length, and precomputed hash

#### Scenario: Precomputed hash matches native
- **WHEN** a constant is created for ASCII, multibyte, and empty literals
- **THEN** its precomputed hash equals the native oracle hash of the same literal bytes

### Requirement: Scalar byte-oracle kernels
The system SHALL implement scalar byte kernels for case-sensitive equality, inequality, byte length, string hashing, and `CONTAINS` with native v0.22.1 byte semantics and null handling, except that `CONTAINS` with an empty needle SHALL be true for every non-null value. The empty-needle rule is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose `Find::operation` overwrites the result with false. Behavior SHALL otherwise be byte-exact against native fixtures for stored string bytes and against committed pure-JVM byte cases for invalid UTF-8 sequences that the native oracle cannot ingest.

#### Scenario: Kernel outputs match native fixtures
- **WHEN** equality, containment, and hash kernels run over fixture values including ASCII, multibyte, empty, and long strings
- **THEN** every result matches the captured native oracle output byte-for-byte, except containment with an empty needle, where every non-null value is contained and the string-kernel manifest records native's false next to Ladybug4j's true

#### Scenario: Empty and over-length needles
- **WHEN** `CONTAINS` evaluates an empty needle over the empty string, an ASCII value and a multibyte value, and a needle longer than the haystack
- **THEN** the empty needle is contained in all three, the over-length needle is not contained, and a null operand gives null

#### Scenario: Hash block and tail structure
- **WHEN** the hash kernel runs on strings of one to 25 bytes
- **THEN** hashes match the native block scheme including the zero-extended partial tail block

#### Scenario: Null hash input
- **WHEN** the hash kernel evaluates a null string
- **THEN** it returns `NULL_HASH` without examining the byte range

#### Scenario: Invalid byte sequences follow pinned byte behavior
- **WHEN** kernels evaluate byte ranges that are not valid UTF-8
- **THEN** results follow the pinned pure-JVM byte semantics and no decoding error is invented at the kernel layer

### Requirement: Dictionary-aware evaluation
When a predicate applies to dictionary-backed string data and the dictionary bytes remain readable for the evaluation, the system SHALL evaluate the predicate once per distinct dictionary value and map per-entry results through the dictionary index to row outputs, without comparing or materializing per-row copies. Null entries SHALL map to null results, and when dictionary bytes are unavailable for the required lifetime the system SHALL fall back to per-row evaluation and record the fallback.

#### Scenario: Each distinct value compared once
- **WHEN** a predicate evaluates over a chunk whose many rows share few dictionary values
- **THEN** the predicate compares each distinct value once and row outputs equal the per-row scalar oracle

#### Scenario: Null dictionary entries
- **WHEN** dictionary entries are null
- **THEN** their rows produce null results without byte comparison

#### Scenario: Unavailable dictionary bytes fall back
- **WHEN** the dictionary bytes cannot remain readable for the evaluation
- **THEN** per-row evaluation produces identical results and the fallback is recorded in the counters

### Requirement: Kernel accounting
The system SHALL record per dictionary predicate evaluation the rows evaluated, the bytes examined, the dictionary comparisons avoided, and the per-row fallbacks with their reason, and SHALL expose the counters deterministically. No counter SHALL name a vector or scalar string path.

#### Scenario: Counters are stable and attributed
- **WHEN** the same dictionary predicate evaluation runs twice over the same input
- **THEN** both runs report identical rows evaluated, bytes examined, comparisons avoided, and fallbacks

#### Scenario: Counters name no string path
- **WHEN** a counter snapshot is taken after a dictionary predicate evaluation
- **THEN** it holds no vector-path or scalar-path row count and no path decision

### Requirement: Position-preserving string projections
A string kernel that produces a per-row value SHALL write each result at the input row's position in an output vector sharing the input row domain, and SHALL publish the input selection unchanged for that output. Rows outside the selection MUST NOT become logically visible.

#### Scenario: Sparse selection projection
- **WHEN** an equality projection evaluates a `BITMASK` selection of rows 3, 700, and 2,047
- **THEN** results are written at rows 3, 700, and 2,047 of the output, the output's selection equals the input selection, and the compaction counter is zero

#### Scenario: Null rows in projection
- **WHEN** a selected input row is null
- **THEN** the output row at the same position is null

### Requirement: Selection-refining string predicates
A string kernel used as a filter SHALL refine the chunk's selection in the input row domain through the selection writer, keeping exactly the selected rows whose predicate is true and non-null, without copying or compacting column data.

#### Scenario: Filter refines in place
- **WHEN** a `CONTAINS` filter evaluates an `INDEXED` selection
- **THEN** the published selection holds the matching input positions in ascending order and no column bytes are copied

#### Scenario: Filter on all-null or empty input
- **WHEN** every selected row is null or the selection is empty
- **THEN** the published selection is empty and no byte range is examined

### Requirement: Explicit counted compaction
A consumer that requires results compacted into a dense row domain SHALL request compaction explicitly. Every compaction SHALL be recorded with the `COMPACT` reason, its row count, and its copied bytes. String kernels MUST NOT compact implicitly.

#### Scenario: Requested compaction is counted
- **WHEN** a consumer compacts a sparse string-kernel output into a dense vector
- **THEN** the compaction counter records the rows and bytes under the `COMPACT` reason and the dense values equal the selected sparse values in order

#### Scenario: Kernels never compact
- **WHEN** any string projection or filter runs over any selection form
- **THEN** the `COMPACT` counters are unchanged

### Requirement: String kernel selection and cancellation
String kernels SHALL integrate with the execution selection and validity model: every selection form (`ALL`, `BITMASK` and ordered `INDEXED`) SHALL be accepted, every evaluation SHALL visit selected rows in ascending row order, null validity SHALL yield null outputs, and kernel entries SHALL be bounded per morsel so callers can interleave cancellation checks. Outputs SHALL stay in the input row domain.

#### Scenario: Selection-form equivalence
- **WHEN** the same predicate evaluates over `ALL`, `BITMASK`, and `INDEXED` selections of the same rows
- **THEN** outputs carry identical values and validity at identical input row positions

#### Scenario: Cancellation between morsels
- **WHEN** a caller cancels between per-morsel kernel entries
- **THEN** the caller stops without further kernel invocations and no partial output is published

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

### Requirement: Word-wise ASCII runs
The string functions SHALL find ASCII runs eight bytes at a time, from one unaligned little-endian 64-bit load per word, for the ASCII prefix scans of the grapheme functions and `SIZE`; `LOWER` and `UPPER` SHALL copy each ASCII run of a value once and case-map it eight bytes at a time. Both SHALL give exactly the byte-wise results: the same scan lengths, including native's observable ASCII fast path, and the same bytes. The word-wise path SHALL be kept only while a JMH measurement shows it faster than the byte-wise loop it replaced.

#### Scenario: Word-wise equals byte-wise
- **WHEN** every ASCII byte, every run length from 0 to 40 and every start offset within a word are case-mapped, and a run is scanned with its first non-ASCII byte at every position of a word and one just past its end
- **THEN** the word-wise mapping equals the byte-wise mapping, and the scan stops at the first non-ASCII byte inside the range

#### Scenario: Native values keep
- **WHEN** change 156's string function tests run
- **THEN** every value and error is unchanged
