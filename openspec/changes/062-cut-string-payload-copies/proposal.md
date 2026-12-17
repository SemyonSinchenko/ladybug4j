# Proposal

Draft stub from change 038 (2026-12-17), carrying the string-layout items 038 did not take; the maintainer places it
in the order table.

Depends on: 038-revisit-string-layout-and-zone-maps (dictionary evaluation of string scan predicates).

## Why

038 removed the dictionary copy where a string predicate decides the rows (`str-eq-utf8` at 0.38-0.49 of the 037
tree; design D1). What it left (AWS host C, c7i, scenario `medium`, eager, 1 worker, async-profiler, one session):

- Strings that survive are still copied value by value into offsets and data (`copyRanges`, `copyRun`,
  `writeDenseRanges`), and so is every projected or grouped string: `node-bool` keeps about 35 % there.
- Predicates that may raise (`lower`, `upper` and other functions whose kernel declares a runtime error) and
  predicates over two columns take the row path.
- Medium-cardinality dictionaries (more than half the rows of a window unevaluated) take the row path; evaluating
  only the referenced entries, not the referenced span, is open.
- Dictionary-string pages are pinned per run (009 proposal item).
- LDBC q17 and q19 at SF10 stay at 2.0x native (009 gate), carried by string payloads through joins
  (`writeStringWindow`, `commitUtf8`; 007 handover).

## What Changes

- A measured prototype of a dictionary-preserving or `Utf8View` string vector from scan to filter, projection and
  hash payload (one Arrow-compatible layout; the export contract of change 020 if it changes), judged at LDBC SF1 and
  SF10 and on the scenario string queries, with its decision record either way.
- Dictionary evaluation for referenced entries only, and for predicates that may raise once an entry's error can
  be deferred to the first row that references it.

## Impact

`common` vectors, `storage` string columns, `function/strings` kernels, `processor` hash payloads, Arrow export.
