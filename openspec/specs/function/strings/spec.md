# strings Specification

## Purpose

Defines UTF-8 string semantics for query evaluation: bounded byte-view operands, byte kernels for equality, length, hashing and containment, dictionary-aware evaluation, and the implemented string, grapheme, regex, concatenation, split and distance functions.

## Requirements

### Requirement: Byte-view string operands
String kernels SHALL operate on bounded byte views (retained lease, offset, length) over validated UTF-8 buffers or dictionary entries, MUST NOT own views or decode bytes, MUST read only inside each range, and MUST fail through a closed lease. Vector entry points SHALL bind the data buffer once per morsel and pass per-row offsets and lengths, with no view or byte copy per row. `String`s SHALL be created only for parser constants, errors, API rows, TUI text and changed regex patterns.

#### Scenario: Bounded reads on interior slices
- **WHEN** kernels evaluate values whose byte ranges sit at interior offsets of a larger buffer, or a sliced or unaligned column through the whole-column binding
- **THEN** results are correct, the translated row offsets are used, and no access occurs outside any value's declared byte range

#### Scenario: Whole-column binding
- **WHEN** a predicate evaluates a UTF-8 vector morsel
- **THEN** the kernel path binds the vector data buffer once and passes per-row offsets and lengths, and the row loop creates no buffer-view object per row

#### Scenario: Closed lease fails access
- **WHEN** a kernel is asked to evaluate a view whose lease is closed
- **THEN** the access fails deterministically instead of reading released memory

#### Scenario: Null operand reads no bytes
- **WHEN** a kernel evaluates a null string operand
- **THEN** the null semantics of the kernel are produced without examining the byte range

#### Scenario: String creation stays at boundaries
- **WHEN** a string value flows from storage through predicate evaluation or a string function to a result row
- **THEN** the kernel layers handle bytes only, and `String` objects appear only at the boundary consumers

#### Scenario: Non-ASCII byte semantics
- **WHEN** equality or containment runs over valid non-ASCII UTF-8 values
- **THEN** results match the native oracle's byte-level behavior

### Requirement: Byte kernels
Byte kernels SHALL implement case-sensitive equality, inequality, byte length, string hashing and `CONTAINS` with byte semantics and null propagation: the string hash is the native block scheme, a null hashes to `NULL_HASH`, and `CONTAINS` with an empty needle is true for every non-null value. Results SHALL be byte-exact against the native fixtures for stored strings and against committed pure-JVM cases for invalid UTF-8, for which no decoding error is invented.

#### Scenario: Kernel outputs match native fixtures
- **WHEN** equality, containment and hash kernels run over fixture values including ASCII, multibyte, empty and long strings
- **THEN** every result matches the captured native output, except containment with an empty needle, where every non-null value is contained and the string-kernel manifest records native's false next to Ladybug4j's true

#### Scenario: Empty and over-length needles
- **WHEN** `CONTAINS` evaluates an empty needle over the empty string, an ASCII value and a multibyte value, and a needle longer than the haystack, as a constant and per row, on every tier
- **THEN** the empty needle is contained in all three, the over-length needle is not, a null operand gives null, and every tier equals the row reference evaluator

#### Scenario: Hash block and tail structure
- **WHEN** the hash kernel runs on strings of one to 25 bytes, and on a null string
- **THEN** hashes match the native block scheme including the zero-extended partial tail block, and the null gives `NULL_HASH` without examining the byte range

#### Scenario: Invalid byte sequences
- **WHEN** kernels evaluate byte ranges that are not valid UTF-8
- **THEN** results follow the pinned pure-JVM byte semantics, and no decoding error is raised at the kernel layer

### Requirement: Empty needle
A `CONTAINS` whose needle is the empty string literal and whose haystack is not constant SHALL bind as `IS_NOT_NULL(haystack) OR NULL`, keeping the call's unique name, nullability and rendering and adding no alias. A constant call folds to true. A parameter needle SHALL NOT be read at binding; the kernel decides it per row.

#### Scenario: Constant empty needle
- **WHEN** `MATCH (p:Person) RETURN p.firstName CONTAINS ''` is bound and executed
- **THEN** the column is `CONTAINS(p.firstName,):BOOL`, the item is `OR(IS_NOT_NULL(p.firstName), NULL)`, and the values are true for non-null names and null for null names

#### Scenario: Folded empty needle
- **WHEN** `RETURN "abc" CONTAINS "" AS a, "" CONTAINS "" AS b` is bound
- **THEN** both fold to true

#### Scenario: Parameter empty needle
- **WHEN** `MATCH (p:Person) RETURN p.firstName CONTAINS $needle` is executed with `needle` the empty string, in every execution mode with 1 and 4 workers
- **THEN** the values are true for non-null names and null for null names

### Requirement: Dictionary-aware evaluation
When a predicate applies to dictionary-backed strings whose bytes stay readable for the evaluation, it SHALL be evaluated once per distinct dictionary value through bounded per-entry views and mapped through the dictionary index to rows, copying no row bytes; null entries map to null. Otherwise it SHALL fall back to per-row evaluation and record the fallback. Each evaluation SHALL count rows, bytes examined, comparisons avoided and fallbacks with reason, naming no string path.

#### Scenario: Each distinct value compared once
- **WHEN** a predicate evaluates over a chunk whose many rows share few dictionary values, some of them null
- **THEN** the predicate compares each distinct value once, null entries give null rows without byte comparison, and row outputs equal the per-row scalar oracle

#### Scenario: Unavailable dictionary bytes fall back
- **WHEN** the dictionary bytes cannot remain readable for the evaluation
- **THEN** per-row evaluation produces identical results and the fallback is recorded in the counters

#### Scenario: Counters are stable and attributed
- **WHEN** the same dictionary predicate evaluation runs twice over the same input, and a counter snapshot is taken
- **THEN** both runs report identical rows evaluated, bytes examined, comparisons avoided and fallbacks, and the snapshot holds no vector-path or scalar-path row count and no path decision

### Requirement: String kernel selections
String projections SHALL write each result at the input row's position and publish the input selection unchanged; string filters SHALL refine the selection in the input row domain. Both follow expression/scalar-engine "Selection forms" and "Filter selection", visit selected rows in ascending order, never compact, and are bounded per morsel for expression/scalar-engine "Cancellation between batches".

#### Scenario: Sparse selection projection
- **WHEN** an equality projection evaluates a `BITMASK` selection of rows 3, 700 and 2,047, one of them null
- **THEN** results are written at rows 3, 700 and 2,047, the null row's output is null, the output's selection equals the input selection, and the compaction counter is zero

#### Scenario: Filter refines in place
- **WHEN** a `CONTAINS` filter evaluates an `INDEXED` selection, and then an input whose selected rows are all null or whose selection is empty
- **THEN** the first published selection holds the matching positions in ascending order with no column bytes copied, and the second is empty with no byte range examined

### Requirement: Prefix, suffix and case functions
The registry SHALL implement `STARTS_WITH` (alias `PREFIX`, operator `STARTS WITH`), `ENDS_WITH` (alias `SUFFIX`, operator `ENDS WITH`), `LOWER` (`TOLOWER`, `LCASE`), `UPPER` (`TOUPPER`, `UCASE`) and `INITCAP`. Prefix and suffix compare bytes. Case mapping maps ASCII as the C locale, other code points by the utf8proc 2.4.0 (Unicode 12.1.0) tables generated from `third_party/utf8proc`; invalid UTF-8 fails with a runtime error naming the function and invalid UTF-8.

#### Scenario: Case mapping of non-ASCII values
- **WHEN** `lower` and `upper` run over `Sóló cón tu párejâ`, and `upper` over `ſⱥ𐐨`, `ß` and `ƛ`
- **THEN** they return `sóló cón tu párejâ`, `SÓLÓ CÓN TU PÁREJÂ`, `SȺ𐐀`, `ẞ` and `ƛ`

#### Scenario: INITCAP
- **WHEN** `RETURN initcap('hELLO WORLD')` runs, and `initcap` over invalid UTF-8
- **THEN** it returns `Hello world`, writing the first code point's upper-case encoding whole, and the invalid value fails as `LOWER` does

#### Scenario: Invalid UTF-8
- **WHEN** `lower` evaluates a value holding a truncated two-byte sequence, between two valid values of one batch
- **THEN** it fails with the `LOWER` invalid-UTF-8 error, and the valid values' bytes are unaffected

### Requirement: Trim, repeat, replace and pad functions
`TRIM`, `LTRIM`, `RTRIM` SHALL remove ASCII whitespace (space, `\t` to `\r`). `REPEAT` SHALL return the empty string for a count below one and fail with a runtime error naming the function and the maximum string size of 4294967295 bytes beyond that size. `REPLACE` SHALL replace non-overlapping occurrences from the left; an empty search returns the input. `LPAD`/`RPAD` SHALL cut or pad to a width in code points (negative as zero), padding by code point; an empty pad never pads.

#### Scenario: Values
- **WHEN** `lpad('成績評価', 10, '<')`, `rpad('Bob', 2, '<')`, `replace('aaaa', 'aa', 'b')` and `repeat('ab', -1)` are run
- **THEN** they return `<<<<<<成績評価`, `Bo`, `bb` and the empty string

#### Scenario: Oversized results
- **WHEN** `RETURN repeat('ab', 2147483648)` or `RETURN lpad('hi', 2000000000, '成')` is bound
- **THEN** binding fails with the function's maximum-size runtime error, naming `lpad()/rpad()` for the pad

#### Scenario: Empty pad
- **WHEN** `RETURN lpad('hi', 4294967296, '')` and `RETURN lpad('hello', 2, '')` are run
- **THEN** they return `hi` and `he`

### Requirement: Computed string functions
Each implemented string function SHALL have one per-value definition that writes a computed string into the batch's value writer without a per-value object, with null propagation. A constant call SHALL fold at binding through the same definition, and a folding failure SHALL fail binding with the function's error. Every string, regex and alias name of the native function-name list SHALL bind over `STRING` arguments.

#### Scenario: Column evaluation
- **WHEN** the string functions run over string columns of several batches with null values, in every codegen mode and with one and four workers
- **THEN** every mode and worker count returns the same values, and a null input gives a null result

#### Scenario: Every native string function binds
- **WHEN** each native string function, regex function and alias of the native function-name list is bound over `STRING` arguments
- **THEN** none fails with `LBJ-function-unsupported-builtin`

#### Scenario: No allocation per value
- **WHEN** `CONCAT`, `CONCAT_WS`, `STRING_SPLIT`, `LEVENSHTEIN`, `REGEXP_MATCHES`, `REGEXP_REPLACE` and `REGEXP_EXTRACT_ALL` with a constant pattern run over batches of growing row counts
- **THEN** the allocated heap per extra row stays within the allocation-budget tolerance

### Requirement: Grapheme string functions
The registry SHALL implement `SUBSTR` (alias `SUBSTRING`), `LEFT`, `RIGHT`, `REVERSE`, `ARRAY_EXTRACT` and the `STRING` overloads of `SIZE` and `LIST_EXTRACT` (alias `LIST_ELEMENT`), counting one unit, the grapheme cluster, as utf8proc 2.4.0's grapheme boundaries segment them, whether or not the string has a non-ASCII byte: a CR LF pair is one character everywhere, beyond native `v0.22.1` (upstream #1444), whose ASCII fast path counts it as two. A scan MAY take the byte path over bytes that are ASCII and not CR, each of which is a cluster of its own. An invalid UTF-8 byte SHALL segment as one cluster of its own. String extraction SHALL return the empty string for index 0 and for an index past either end, beyond native (upstream #1441), which clamps to the last or first cluster.

#### Scenario: Clusters of emoji sequences
- **WHEN** `size`, `left(…, 6)` and `reverse` run over `The 😂😃🧘🏻‍♂️🌍🌦️🍞🚗 movie`
- **THEN** they return 17, `The 😂😃`, and `eivom 🚗🍞🌦️🌍🧘🏻‍♂️😃😂 ehT`, keeping `🧘🏻‍♂️` and `🌦️` whole

#### Scenario: Substring positions
- **WHEN** `substr('abcd', p, 1)` runs for p = -99999, 0, 1, 4, 5 and 10000000, and `substring('hello', 2, 9223372036854775807)`
- **THEN** they return the empty string, the empty string, `a`, `d`, the empty string, the empty string, and `ello`, `SUBSTR` being 1-based with an empty result for a start below one or past the cluster count or a length below one

#### Scenario: Extraction past the ends
- **WHEN** `array_extract('abc', 9)`, `array_extract('abc', -9)`, `array_extract('Roma', 0)`, `list_extract('ab', 3)`, `'hello'[-9]`, `'成績'[3]`, `'hello'[-5]` and `'成績'[-1]` run
- **THEN** they return the empty string six times, then `h` and `績`

#### Scenario: CR LF is one character
- **WHEN** `size` runs over `'\r\nab'`, `'\r\nab成'` and `'abcdefgh\r\nxy'`, and `reverse('\r\nab')`, `substring('\r\nab', 2, 1)`, `left('\r\nab', 2)` and `array_extract('\r\nab', 1)` run
- **THEN** the sizes are 3, 4 and 11, and the results are `ba` followed by CR LF, `a`, CR LF followed by `a`, and CR LF

#### Scenario: Negative LEFT and RIGHT counts
- **WHEN** `LEFT` or `RIGHT` takes a negative count
- **THEN** it drops that many clusters from the other end

### Requirement: Regex functions
The registry SHALL implement over `STRING`, with null propagation, `REGEXP_FULL_MATCH` (`=~`, whole value), `REGEXP_MATCHES` (any part), `REGEXP_REPLACE` (optional option), `REGEXP_EXTRACT`/`REGEXP_EXTRACT_ALL` (optional `INT64` group) and `REGEXP_SPLIT_TO_ARRAY`, each a per-value definition over an evaluator-owned pattern cache recompiling only when the pattern text changes. Patterns SHALL use the `java.util.regex` syntax and semantics (as Neo4j's `=~` does) of SafeRE, not native's RE2 syntax; this is a deliberate divergence from native, so a pattern whose meaning differs between the two dialects (`(?U)`, `$` before a final line terminator, `.` and line terminators, `(?i)` outside ASCII, POSIX classes, `\p{IsLatin}`) follows `java.util.regex`. Patterns compile with SafeRE from their text, unescaped only once: a literal pattern by the string-literal rule, a parameter or row pattern not at all, beyond native `v0.22.1` (upstream #1248), which halves backslash pairs once more except in a non-literal `REGEXP_REPLACE` pattern. Each value is matched by the pattern's one matcher re-targeted at its bytes, as trusted UTF-8. SafeRE is an optional module (`org.safere`): without it the binder SHALL refuse every regex call with `LBJ-function-regex-functions` before folding or execution.

#### Scenario: Values
- **WHEN** `REGEXP_FULL_MATCH("peter_n@example.com", ".*\\.com")`, `REGEXP_MATCHES('anabanana', '(an)*')`, `REGEXP_REPLACE('hello', '[lo]', '-')`, `REGEXP_REPLACE('hello', '[lo]', '-', 'g')`, `regexp_extract('hello_world', '([a-z ]+)_?', 1)`, `regexp_extract_all('hello', '()', 1)` and `regexp_split_to_array('hello world! 42?', 'o')` are run
- **THEN** they return true, true, `he-lo`, `he---`, `hello`, six empty strings, and `[hell, w,rld! 42?]`

#### Scenario: Java pattern syntax
- **WHEN** `regexp_extract('aaa', '(?U)a+')`, `'x' =~ '\\p{IsLatin}'`, `regexp_matches('b', '^[[:alpha:]]$')`, `regexp_matches('a\nb', '(?m)^b')` and `'ab\r' =~ 'ab.*'` are run
- **THEN** they return `aaa`, true, false, true and false, as `java.util.regex` does

#### Scenario: Pattern per row
- **WHEN** the six functions and `=~` run over rows whose pattern column changes between rows, in every codegen mode and with one and four workers
- **THEN** every row uses its own pattern and every mode returns the recorded values

#### Scenario: Constant pattern compiles once
- **WHEN** `REGEXP_MATCHES` runs with a constant pattern over many batches
- **THEN** the pattern is compiled once per evaluator, and the allocated heap per extra row stays within the allocation-budget tolerance

#### Scenario: One unescape for literal and row patterns
- **WHEN** `regexp_replace('a\\b', '\\\\', 'X')` and `'a\\b' =~ 'a\\\\b'` run, and `UNWIND ['\\\\'] AS p RETURN regexp_replace('a\\b', p, 'X'), regexp_matches('a\\b', p)` runs in every codegen mode with one and four workers
- **THEN** they return `aXb`, true, `aXb` and true: the pattern text `\\` matches one backslash whether it came from a literal or a row

### Requirement: Regex replacement
`REGEXP_REPLACE` SHALL replace the leftmost match, or with the option every match as RE2 `GlobalReplace` does (an empty match right after the previous one skips one UTF-8 character). In the replacement `\0` to `\9` insert a group and `\\` a backslash; a group above the group count leaves the value unchanged; another backslash sequence leaves it unchanged for one replacement and ends that match's text globally. The option SHALL be the `STRING` literal `g`.

#### Scenario: Replacement rules
- **WHEN** `regexp_replace('banana', 'a*', '-', 'g')`, `regexp_replace('abc', '(b)', '<\\1>')`, `regexp_replace('abc', 'b', '\\1')` and `regexp_replace('abc', 'b', 'x\\q', 'g')` are run
- **THEN** they return `-b-n-n-`, `a<b>c`, `abc` and `axc`

#### Scenario: Replace option
- **WHEN** `RETURN REGEXP_REPLACE('this is a team', 'is', '*??', 'l')` is bound, and the option is a non-literal or a non-`STRING`
- **THEN** it fails with a binder error naming the only supported option `g`, or one naming the option expression and the expected literal or `STRING`

### Requirement: Regex extraction, splitting and invalid patterns
`REGEXP_EXTRACT` SHALL return the group (default 0) of the leftmost match, or the empty string without a match or for a non-participating group; `REGEXP_EXTRACT_ALL` the group of every match, an empty match advancing one UTF-8 character; `REGEXP_SPLIT_TO_ARRAY` the non-empty parts between matches, an empty match advancing one UTF-8 character. A group outside 0 to the group count fails with a runtime error naming the group index. A pattern SafeRE rejects never matches and has group count -1.

#### Scenario: Invalid patterns and groups
- **WHEN** `regexp_matches('abc', '(')`, `regexp_replace('abc', '(', 'x')`, `regexp_split_to_array('abc', '(')`, `regexp_split_to_array('', '(')`, `regexp_extract('abc', '(')` and `regexp_extract('abc', 'b', -1)` are run
- **THEN** they return false, `abc`, `[abc]` and no part, and the last two fail with the group-index runtime error

### Requirement: Concatenation, split and distance functions
The registry SHALL implement `CONCAT` (non-null `STRING` or untyped-null arguments in order, never null; other types unsupported), `CONCAT_WS` (null iff the separator is, else joining non-null arguments), `SPLIT_PART(s, sep, i)` (1-based, empty out of range), `STRING_SPLIT` (`STR_SPLIT`, `STRING_TO_ARRAY`; `LIST(STRING)`, `''` giving one empty part) and `LEVENSHTEIN` (`INT64` byte distance). Splits drop empty parts but the last and split each byte for an empty separator; nulls give null.

#### Scenario: Values
- **WHEN** `concat('a', NULL, 'c')`, `concat()`, `concat_ws(',', 'a', NULL, 'b')`, `concat_ws(NULL, 'a')`, `string_split('a,,b', ',')`, `string_split('a,b,', ',')`, `string_split('abc', '')`, `levenshtein('kitten', 'sitting')` and `levenshtein('é', 'e')` are run
- **THEN** they return `ac`, the empty string, `a,b`, null, `[a, b]`, `[a, b, ]`, `[a, b, c]`, 3 and 2

#### Scenario: CONCAT_WS arguments
- **WHEN** `RETURN concat_ws(',')` and `RETURN concat_ws(',', 1)` are bound
- **THEN** they fail with binder errors naming the argument count 1 and the non-string type `INT64` respectively

#### Scenario: Split parts
- **WHEN** `split_part('a,,b', ',', 2)`, `split_part('a,', ',', 2)`, `split_part('Alice', '', 5)` and `split_part('a,b', ',', 0)` run
- **THEN** they return `b`, the empty string, `e`, and the empty string

### Requirement: The + operator over strings and lists
Native's `+(STRING, STRING)` SHALL concatenate through the `CONCAT` definition and `+(LIST, LIST)` through `LIST_CONCAT`'s bind rule and definition, each named `+(a,b)` as native names it. A null operand SHALL give null for both; native's string `+` runs `CONCAT`'s null-skipping kernel instead (`NULL + 'b'` is `'b'`; `upstream-defects.md`), while its list `+` gives null as here. A string `+` over nullable operands SHALL be bound as `CASE WHEN a IS NULL OR b IS NULL THEN NULL ELSE CONCAT(a, b) END` under that name.

#### Scenario: String and list concatenation
- **WHEN** `p.last + ', ' + p.first` runs over rows where `p.last` is null on some, and `RETURN [1, 2] + [3], [1] + NULL`, interpreted and with generated code
- **THEN** the first returns `'<last>, <first>'` or null, in a column named `+(+(p.last,, ),p.first)`, and the second `[1, 2, 3]` and null in columns named `+(LIST_CREATION(1,2),LIST_CREATION(3))` and `+(LIST_CREATION(1),)`

#### Scenario: Mismatched lists
- **WHEN** `RETURN [1] + ['a']` is bound
- **THEN** it fails with native's message `Cannot bind LIST_CONCAT with parameter type INT64[] and STRING[].`

### Requirement: Word-wise ASCII runs
The byte-path scans of the grapheme functions and `SIZE` (bytes that are ASCII and not CR), and the ASCII runs of `LOWER` and `UPPER`, MAY be processed eight bytes at a time; results SHALL equal the byte-wise results exactly: the same scan lengths and the same bytes.

#### Scenario: Word-wise equals byte-wise
- **WHEN** every ASCII byte, every run length from 0 to 40 and every start offset within a word are case-mapped, and a run is scanned with its first non-ASCII byte at every position of a word and one just past its end
- **THEN** the word-wise mapping equals the byte-wise mapping, and the scan stops at the first non-ASCII byte inside the range

#### Scenario: Word-wise byte-path scan stops at CR
- **WHEN** a run of filler bytes (a letter, `0x0C`, `0x0E`, `0x00`, `\n`, `0x7F`) is scanned with its first CR or non-ASCII byte at every position of a word, later CRs after it, and a CR just past its end
- **THEN** the scan stops at the first CR or non-ASCII byte inside the range

### Requirement: Word-wise string order, equality and search
String order (the native `string_t` comparison), string equality and the candidate search of `CONTAINS` MAY read eight bytes at a time; results SHALL equal the byte-wise definitions exactly: order by unsigned bytes with a proper prefix first, equality only for equal lengths and bytes, and `CONTAINS` true exactly when a naive search finds the needle, at every byte offset of either operand.

#### Scenario: Word-wise order and equality equal byte-wise
- **WHEN** pairs of strings that share prefixes of every length from 0 to 29, differ in high bytes, are sometimes identical, and start at unaligned offsets are compared and tested for equality
- **THEN** the sign of every comparison and every equality equal those of a byte-by-byte unsigned reference

#### Scenario: Word-wise search equals a naive search
- **WHEN** needles are searched in haystacks where the needle's first byte recurs, sits beside bytes that a zero-byte word test flags falsely, and starts at unaligned offsets
- **THEN** `CONTAINS` agrees with a naive search on every pair

### Requirement: Literal full-match patterns skip the regex machine
`REGEXP_FULL_MATCH` and `=~` with a pattern that is a literal of printable ASCII characters other than the metacharacters `\ . + * ? ( ) | [ ] { } ^ $`, or such a literal (possibly empty) followed by `.*`, SHALL decide a value from its bytes while every byte read is ASCII: a literal pattern matches only its own bytes, and a literal followed by `.*` matches a value that starts with the literal and has no `\n` after it. A value whose bytes reach a non-ASCII byte before the answer is known SHALL be matched by the regex machine. The result SHALL equal the regex machine's for every value, including line terminators, multi-byte characters and invalid UTF-8.

#### Scenario: The byte test agrees with the regex machine
- **WHEN** the patterns `a.*`, `abc`, `ab`, `.*`, the empty pattern, `a`, `b c.*` and `aé.*` fully match random values built from ASCII letters, a space, `\n`, `\r`, `é`, an overlong `a`, an overlong `\n`, a truncated lead byte, a stray continuation byte and an overlong four-byte `\n`, read from an offset inside a larger buffer
- **THEN** every result equals the vendored RE2/J machine's anchored match of the same bytes

#### Scenario: Only literal and literal-prefix patterns take the byte test
- **WHEN** the patterns `a.*`, `.*`, `ab c-#.*`, `abc`, the empty pattern, `a\.*`, `a.+`, `(?s)a.*`, `é.*`, `a[b].*`, `a.*b`, a pattern with a tab, and the invalid `a(` are compiled
- **THEN** the first five take the byte test and the others do not
