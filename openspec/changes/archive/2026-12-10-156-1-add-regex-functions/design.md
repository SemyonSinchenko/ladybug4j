# Design

## Context

Change 156 (design D7) left native's six regex functions and the `=~` operator unsupported,
because matching native's RE2 dialect needs an RE2 implementation on the JVM. On 2026-12-10
the maintainer approved RE2/J ("some difference on corner cases is OK"). Reading RE2/J's
source then showed that its public API cannot match without objects per value: it takes a
whole exactly-sized `byte[]` or a `CharSequence`, wraps every input in two objects
(`Utf8MatcherInput`, `UTF8Input`), copies the capture positions into a new array per match,
and takes and returns its pooled `Machine` through an atomic per match. The hot-path rule of
`AGENTS.md` allows no object per value and no raised allocation budget. The maintainer chose
option B: vendor RE2/J's source with a small patch, because RE2/J releases about once a
year. This change is numbered 156.1 and runs after change 158.

Native (`src/function/string/`, `src/include/function/string/functions/`):
- `REGEXP_FULL_MATCH` is `RE2::FullMatch`; `REGEXP_MATCHES` is `RE2::PartialMatch`; the
  parser turns `a =~ b` into `REGEXP_FULL_MATCH(a, b)`.
- `REGEXP_REPLACE` is `RE2::Replace`, or `RE2::GlobalReplace` with the option `'g'`.
- `REGEXP_EXTRACT`, `REGEXP_EXTRACT_ALL` and `REGEXP_SPLIT_TO_ARRAY` iterate `RE2::Match`
  with native's own loops.
- `RegexpBindData::getRegex` keeps the last compiled pattern per evaluator and recompiles
  only when the pattern text changes; a `STRING` literal pattern is compiled at binding.
- An invalid pattern is cached too. RE2 then logs, never matches, and reports -1 capturing
  groups.

## Goals / Non-Goals

Goals: native's values, errors and escape rules for all six functions and `=~`; one
definition per function under the change 105 kernel contract; no object per value; constant
calls folded through the same definitions.

Non-goals: RE2's DFA and native's matching speed (RE2/J is an NFA); implicit casts of
non-`STRING` arguments (they keep `LBJ-binder-unsupported-casts`, as in change 156); exact
agreement with RE2 on corner cases of the dialect.

## Decisions

### D1. Vendored RE2/J

RE2/J 1.9 (Maven Central `com.google.re2j:re2j:1.9`, sources jar SHA-256
`3cdb89eebdfbb13260f2140aeddb36b9c0189bfebf40378d630d66599e46edfa`, license from tag
`re2j-1.9`) lives in a new Gradle subproject `:re2j` under the package
`io.github.semyonsinchenko.ladybug4j.re2j`. It is renamed so that it cannot clash with
another RE2/J on a user's classpath next to the fat jar. The upstream files keep their bytes
except the package and import lines and the patch below. `re2j/provenance.yaml` records the
upstream coordinates, the checksum and every local change. `licenses/re2j-BSD-3-Clause.txt`
holds the license, and `THIRD_PARTY_NOTICES.md` has a row for it.

The module is classified as vendored third-party code:
- `checkFormat` and `formatJava` exclude it, so upstream formatting stays diffable;
- the architecture scans of hand-written main sources (`ExhaustiveSwitchArchitectureTest`)
  skip it, because upstream switches carry `default` branches over its own enums;
- the dependency-edge table lists it with no outgoing edges, and only `function` depends on
  it.

The patch adds the public class `Utf8Matcher` and nothing else public:
- `Utf8Matcher.compile(String)` compiles with RE2/J's default flags (Perl-like syntax,
  UTF-8, Unicode groups), which correspond to native RE2's default options.
- One matcher owns one `Machine`. It is not taken from RE2/J's pool, so no atomic runs per
  match. The matcher is worker-local, like every other evaluator scratch.
- It also owns one reusable UTF-8 input over a caller-supplied `byte[]` and a length, and
  one capture array. `find(bytes, length, from, anchorBoth)` fills the capture array in
  place.

So a match allocates nothing in steady state. The machine's thread pool and queues grow to
the pattern's size once.

### D2. Pattern cache and scratch

`RegexCache` (function kernel, `WORKER_LOCAL`, one per evaluator) is created by
`StructuralContext` for the regex implementations, like `PatternCache` for datetime
patterns. It holds:
- the previous pattern's bytes;
- the compiled matcher, or a marker for an invalid pattern;
- a subject scratch `byte[]` that grows geometrically, into which each value is copied once
  with `MemorySegment.copy`.

A pattern whose bytes equal the previous one reuses the matcher. A changed pattern creates
one `String`, then compiles (the one exception the "String operation boundaries"
requirement now names). A constant pattern therefore compiles once per evaluator, and a
pattern column compiles only when its text changes from the previous row, as native does.

### D3. Escapes

Native replaces every `\\` in a pattern with `\` (`parseCypherPattern`) before compiling. It
does this for a literal pattern at binding, and for a non-literal pattern at run time,
except in `REGEXP_REPLACE`, whose non-literal pattern compiles as given.

Here every kernel applies the replacement as it compiles, except the one of the internal
function `_REGEXP_REPLACE_RAW` (implementation `REGEXP_REPLACE_RAW`). The binder binds a
`REGEXP_REPLACE` call whose pattern is not a `STRING` literal to that function, under the
call's own name and rendering, so a literal's bound value and its unique name stay as written.
Only a `LiteralExpression` of type `STRING` among the bound arguments counts as a literal; a
parameter does not, just as native's `ExpressionType::LITERAL` test excludes it.

### D4. Semantics

These are ports of native's loops over RE2/J matches, with positions as byte offsets into
the value:
- **Full match:** anchored at both ends.
- **Partial match:** unanchored.
- **Replace (`RE2::Replace`):**
  - the replacement's highest `\n` must not exceed the group count (an invalid pattern
    counts -1), else the value is returned unchanged;
  - else the leftmost match is replaced by the rewrite;
  - a rewrite error (a backslash before anything other than a digit or a backslash) also
    returns the value unchanged.
- **Global replace (`RE2::GlobalReplace`):**
  - the same group check applies;
  - after each match, the search continues at the match end;
  - an empty match at the end of the previous match copies one UTF-8 character (one byte
    when it does not decode) and is not replaced;
  - a rewrite error ends that match's replacement text without failing.
- **Extract:**
  - a group outside `[0, group count]` fails with `Runtime exception: Regex match group
    index is out of range`, checked before matching, so an invalid pattern fails for every
    group;
  - no match, or a group that did not participate, gives the empty string.
- **Extract all:**
  - the same group check applies;
  - after a match, the search continues at its end;
  - after an empty match it continues one byte later, then skips UTF-8 continuation bytes;
  - each match's group is appended.
- **Split:**
  - non-empty text before each match is a part;
  - an empty match advances one byte;
  - the text after the last match is a part when not empty;
  - the empty value gives no part.

RE2/J's corner-case differences from RE2 (Unicode table versions, RE2-only flags, invalid
UTF-8 subjects) are accepted, per the maintainer's approval.

### D5. Kernels and outputs

`RegexDefinitions` holds one delegation per function and arity. The bodies are in
`function.string.RegexFunctions`.

The kernels are `STRUCTURAL` with an unfusable reason ("uses a compiled pattern, and the
fused stage ABI has no borrowed state"), like the datetime pattern kernels:
- The Boolean kernels return a `boolean`.
- `REGEXP_REPLACE` and `REGEXP_EXTRACT` append into the `ValueWriter` with the incremental
  text API of change 156.
- The list kernels append string elements to a `ListWriter`. `ListWriter.appendText` copies
  each element's bytes into a governor-accounted buffer. At `finish` it publishes the
  batch's string elements with one `reserveUtf8` and one `commitUtf8` on the child vector,
  because a per-element `appendUtf8` rewrites the offsets tail to the child's capacity on
  every call. A batch whose `ListWriter` appends text appends nothing else to that child.

The fallible kernels have `…Failure` methods with the group message. The two-argument
extract overloads pass group 0. The four-argument `REGEXP_REPLACE` receives the validated
option and ignores it.

### D6. Binding

- `REGEXP_REPLACE`'s option argument is checked as native's `getExecFunc` does: a
  non-literal option gives `<expr> has type <expression type> but LITERAL was expected.`; a
  non-`STRING` literal gives `<expr> has data type <type> but STRING was expected.`; any
  value other than `g` gives `regex_replace can only support global replace option: g.`.
- The `=~` operator parses to `REGEXP_FULL_MATCH`. Parser code 83 (`REGEX_MATCH`) is
  retired.
- A constant call folds through the engine (`ConstantExpressionEvaluator`), as change 156's
  string functions do. A Boolean regex result counts as a text-family function for that
  route.

## Risks / Trade-offs

- **Vendored code to own:** about 11k lines. RE2/J changes rarely; an update re-applies the
  patch recorded in `provenance.yaml`.
- **Matching speed:** RE2/J's NFA is slower than native's DFA on long values. No gate is set
  here.
- **Pattern columns:** a column whose pattern changes on every row compiles on every row,
  creating one `String` and the compiled program each time, as native compiles per changed
  row.

## Gate record

`checkFormat` passed on AWS host B. `check` on host B passed except for:
- `checkDatasetManifest`, which fails at HEAD as well;
- `pythonTest`, because the host's Python environment has no pytest ("No module named pytest"); the Python suite passed locally (842 passed, 1 skipped, including the new regex test);
- `common:allocationTest`'s `SpillAllocationTest` (read heap bytes per batch 2054 → 2123 under full-check load), which passed twice when rerun alone and does not touch code of this change.
