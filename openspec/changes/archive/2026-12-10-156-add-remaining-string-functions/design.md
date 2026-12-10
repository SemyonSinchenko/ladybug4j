# Design

## Context

Before this change the byte-string family had `CONTAINS` only; every other native
`v0.22.1` string function failed with `LBJ-function-unsupported-builtin`, and the
`STARTS WITH` and `ENDS WITH` operators failed in the binder. The main spec
`function/byte-strings` forbade code-point-dependent and case-changing operations.

The proposal names change 155 (the LDBC parity gate) as a dependency. The maintainer
ordered the night run 2026-12-09 as 152 → 153 → 154 → 156 → 157 → 158 with "GDS,
benchmarks, etc. are postponed", so 156 runs before 155. Nothing in this change reads
a 155 result; the dependency only placed the change after a measurement checkpoint.

Native's string functions (`src/include/function/string/vector_string_functions.h`):
`ARRAY_EXTRACT`, `CONCAT`, `CONCAT_WS`, `CONTAINS`, `ENDS_WITH`/`SUFFIX`, `INITCAP`,
`LEFT`, `LEVENSHTEIN`, `LOWER`/`TOLOWER`/`LCASE`, `LPAD`, `LTRIM`, `REPEAT`, `REPLACE`,
`REVERSE`, `RIGHT`, `RPAD`, `RTRIM`, `SPLIT_PART`, `STARTS_WITH`/`PREFIX`,
`STRING_SPLIT`/`STR_SPLIT`/`STRING_TO_ARRAY`, `SUBSTR`/`SUBSTRING`, `TRIM`,
`UPPER`/`TOUPPER`/`UCASE`, and six regex functions (`REGEXP_FULL_MATCH`,
`REGEXP_MATCHES`, `REGEXP_REPLACE`, `REGEXP_EXTRACT`, `REGEXP_EXTRACT_ALL`,
`REGEXP_SPLIT_TO_ARRAY`).

## Goals / Non-Goals

Goals: the code-point functions of the first tranche (D1), one definition per function
under the change 105 kernel contract, native values and error texts, constants folded
through the same definitions.

Non-goals: new string types, a SIMD flavor (none is proposed, so no kernel decision
record), the regex functions (D7).

## Decisions

### D1. Tranche

This change implements `STARTS_WITH`/`PREFIX`, `ENDS_WITH`/`SUFFIX` (functions and the
`STARTS WITH`/`ENDS WITH` operators), `LOWER`/`TOLOWER`/`LCASE`,
`UPPER`/`TOUPPER`/`UCASE`, `INITCAP`, `TRIM`, `LTRIM`, `RTRIM`, `REPEAT`, `REPLACE`,
`LPAD` and `RPAD` (first tranche), and the grapheme functions `SUBSTR`/`SUBSTRING`,
`LEFT`, `RIGHT`, `REVERSE`, `ARRAY_EXTRACT` with the `STRING` overloads of `SIZE` and
`LIST_EXTRACT`/`LIST_ELEMENT` (second tranche, D8). `SPLIT_PART` joins the second tranche (D9). The variable-arity and list-output
functions (`CONCAT`, `CONCAT_WS`, `STRING_SPLIT`) and `LEVENSHTEIN` stay
`LBJ-function-unsupported-builtin` and move to follow-up changes (see “Follow-ups”);
each needs a mechanism the first two tranches do not have (variable arity in the kernel
contract, list output from a string kernel, per-call scratch).

### D2. One definition, incremental string output

Each function is one static method of `StringDefinitions` over
`(MemorySegment, long offset, int length)` operands, delegating to
`function.string.TextFunctions`. A computed string is appended into the batch's
`ValueWriter` with a new incremental API (`beginText`, `appendByte`, `appendBytes`,
`appendCodePoint`, `endText`, `discardText`) that writes into the same accounted
computed-bytes buffer as `writeText`, so no `String`, `byte[]` or object is created per
value. A failing value discards its partial bytes. The computing kernels are
`STRUCTURAL` with an unfusable reason (the fused-stage ABI has no string output);
`STARTS_WITH` and `ENDS_WITH` are byte-string kernels like `CONTAINS`.

One batch's computed strings share one Java array, so a batch whose strings pass
2,147,483,631 bytes fails with `Runtime exception: the computed strings of one batch
would exceed 2147483631 bytes.`; native allows a single string up to 4,294,967,295
bytes.

### D3. Constants

A constant call of these functions folds through the execution engine
(`ConstantExpressionEvaluator`), the route list constants already take, instead of a
second implementation in `ConstantFolder`. A folding error is native's runtime error
with its `Runtime exception: ` prefix, raised at bind time as native's folding does.

### D4. Case mapping and invalid UTF-8

Native maps ASCII through the C locale's `tolower`/`toupper` and other code points
through `utf8proc_tolower`/`utf8proc_toupper` of its bundled utf8proc 2.4.0 (Unicode
12.1.0); these are simple, one code point to one code point, mappings. The JVM's
`Character` tables are Unicode 16 in JDK 25 and differ in 70 lower-case and 71
upper-case mappings (utf8proc upper-cases `ß` to `ẞ` and keeps `ƛ`; the JVM keeps `ß`
and maps `ƛ`). So `tools/generate-utf8proc-tables.py` compiles a dumper against the
pinned `third_party/utf8proc` and writes `utf8proc-tables.txt` (the case mappings that
are not the identity, and the grapheme boundary class ranges), with the source hashes
and utf8proc's MIT notice; `Utf8procTables` reads it once and looks code points up by
binary search. The encoded length may change (`ſ` → `S`); the output is sized per
value, so this is exact.

Native decodes with `utf8proc_codepoint`, which fails only for a continuation lead byte,
a lead byte above `0xF7`, or a surrogate, does not check continuation bytes, and reads
past the value's end for a truncated sequence. Native's comment states invalid UTF-8
should never reach a string column. Here every invalid sequence (a bad lead, a bad or
missing continuation byte, an overlong form, a surrogate, a value above U+10FFFF) fails
with native's message `Failed calling LOWER: Invalid UTF-8.` or `… UPPER …`. Reading
past the value cannot be mirrored, and decoding garbage would invent values.

### D5. INITCAP

Native lower-cases the string and then writes the upper-case encoding of the first code
point over the lower-case one in place; when their encodings differ in length the
result is corrupt. Here the upper-case encoding is written whole. Invalid UTF-8 fails
with the `LOWER` message, as native's first step does.

### D6. Pad, repeat, trim, replace

- `TRIM`, `LTRIM`, `RTRIM` remove ASCII whitespace (space, `\t` to `\r`), as native's
  `isspace` in the C locale.
- `REPEAT` returns the empty string for a count below one or an empty input, and fails
  with `repeat(): the result would exceed the maximum string size of 4294967295 bytes.`
  when the result would pass `string_t::MAX_LENGTH`.
- `LPAD` and `RPAD` count code points in the source and pad; a negative width is zero; an
  empty pad never pads, so the result is the source cut to the width whatever the width.
  A non-empty pad fails with `lpad()/rpad(): …` when native's `paddedSize` passes the
  maximum.
- `REPLACE` with an empty search string returns the input; matches are found left to
  right without overlap.

### D7. Regex functions (open, for the maintainer)

Native's regex functions use RE2's dialect. Matching it needs an RE2 implementation on
the JVM (RE2/J, a new dependency) or a translation from RE2 to `java.util.regex` that
rejects everything whose semantics differ. A new dependency is the maintainer's
decision, so the regex functions keep `LBJ-function-unsupported-builtin` in this
change.

### D8. Grapheme clusters

Native segments with `utf8proc_grapheme_callback` (utf8proc 2.4.0, TR29 rules as of
Unicode 12.1 with utf8proc's GB11 and GB12/13 state). `Utf8procTables` carries the
boundary class ranges from the same generated resource as D4 and a line-for-line copy
of `grapheme_break_simple` and `grapheme_break_extended`. At a cluster boundary the
state equals the class of the cluster's first code point, so a cluster walk can restart
at any boundary.

Each function keeps native's ASCII fast path and its scan length, because the fast path
is observable: `SUBSTR`, `ARRAY_EXTRACT` and `SIZE` count bytes when the scanned prefix
is ASCII, so a CR LF pair counts as two there and as one cluster on the grapheme path.
`SIZE` of a string is native's `ListLen`: the byte length when the whole string is
ASCII, else the cluster count. `LIST_EXTRACT` over a string returns the empty string
when the index passes the byte length, then extracts as `ARRAY_EXTRACT`.

Where native has undefined behavior the result here is defined: `ARRAY_EXTRACT('', i)`
for `i` > 0 reads the byte before the string natively and returns the empty string here;
an invalid UTF-8 byte is one cluster of class Other, where native reads past the
sequence. `REVERSE` writes each cluster at its mirrored offset (`ValueWriter.extendText`
and `putText`), so it is linear in the value's length, as native is.

### D9. SPLIT_PART

Native splits with `StringUtils::split(input, separator)`, whose default drops empty
parts except the last one, and whose `findDelim` with an empty separator splits after
every byte but the last, so a multi-byte character can be cut into invalid UTF-8; that
byte behavior is kept. For an empty input and an empty separator native computes a
negative size and `substr` throws; here the only part is the empty string.

## Risks / Trade-offs

- Constant folding through the engine costs one small evaluator run per constant string
  call at bind time; plans with many such constants bind more slowly. This is the same
  cost list constants already pay.
- The `byte-strings` boundary requirement changes: code-point and case operations are
  now implemented, and the remaining code-point and collation operations keep the
  unsupported diagnostic.

## Follow-ups

The proposal lists the whole native string set. This change narrows to the functions
above and leaves, for changes the maintainer numbers:

- `CONCAT` and `CONCAT_WS` (variable arity in the kernel contract; native `CONCAT` skips
  null arguments), `STRING_SPLIT`/`STR_SPLIT`/`STRING_TO_ARRAY` (a string kernel with
  list output), and `LEVENSHTEIN` (per-call scratch of the second operand's length,
  which the per-value contract cannot allocate).
- The six regex functions, after the maintainer decides on an RE2 implementation (D7).

## Gate record

`check` on AWS host B passed except `checkDatasetManifest` (fails at HEAD as well) and
`DatabasePageCacheTest` (memory limit under full-check load; it passes alone). One full
run stopped `main:test` at its 15-minute task timeout: the module's serial test time is
about 885 s on host B, of which this change's tests take under 5 s, and `main:test` run
alone passed every test in 14 min 59 s. The Python suite passed locally (838 passed, 1
skipped).
