# Proposal

Depends on: 156-add-remaining-string-functions (string output, constant folding through the
engine), 158-add-blob-uuid-and-json-types (runs before this change in the order table).

## Why

Native `v0.22.1` has six regex functions and the `=~` operator. Change 156 left them
unsupported (its design D7) because matching native's RE2 dialect needs an RE2
implementation on the JVM, a new dependency. On 2026-12-10 the maintainer approved RE2/J,
and then chose to vendor its source with a small patch (option B) so that matching
allocates nothing per value.

## What Changes

- A vendored, patched copy of RE2/J 1.9 in a new `:re2j` subproject (package
  `io.github.semyonsinchenko.ladybug4j.re2j`), with its BSD-3-Clause license, a provenance
  record, and a matcher over a reused UTF-8 byte range with a worker-local machine and
  reused capture positions.
- `REGEXP_FULL_MATCH`, `REGEXP_MATCHES`, `REGEXP_REPLACE` (three arguments, and four with
  the global option `'g'`), `REGEXP_EXTRACT` and `REGEXP_EXTRACT_ALL` (two and three
  arguments), `REGEXP_SPLIT_TO_ARRAY`, and the `=~` operator. Each has one per-value
  definition, native's null propagation, native's Cypher escape handling of the pattern,
  native's replacement rules, and native's behavior for invalid patterns.
- A per-evaluator compiled-pattern cache, so a constant pattern compiles once and a
  pattern column compiles only when its text changes.
- `ListWriter` gains string elements, for the two list-output functions.

## Non-goals

- Implicit casts of non-`STRING` arguments; as in change 156 they keep
  `LBJ-binder-unsupported-casts`.
- RE2's DFA: RE2/J has only the NFA, so performance against native is not a goal here.
- `CONCAT`, `CONCAT_WS`, `STRING_SPLIT` and `LEVENSHTEIN` (change 156 follow-ups).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `function/byte-strings`, `binder/query-binding`, `parser/cypher`, `architecture/ladybug-contracts`.

## Impact

New `:re2j` module; `parser`, `binder`, `function`, `expression`; the dependency-edge
table, the architecture map, `THIRD_PARTY_NOTICES.md`, `licenses/`, the support matrix and
the build manifest.
