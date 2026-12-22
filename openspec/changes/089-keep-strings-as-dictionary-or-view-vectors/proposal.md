# Proposal

Draft stub from change 062 (2026-12-22), carrying the string-layout items 062 did not take; the maintainer places it
in the order table.

Depends on: 062-cut-string-payload-copies (dictionary evaluation of predicates that may raise).

## Why

062 took one item of its proposal: stages that may raise (`lower`, `upper`, casts of a string) evaluate dictionary
entries and raise an entry's error only at a row that references it. The rest needs its own change, because each
item changes a shared layout or a contract and needs a fair prototype to be judged:

- Strings that survive a scan are still copied value by value into offsets and data (`copyRanges`, `copyRun`,
  `writeDenseRanges`), and so is every projected or grouped string: 038 measured `node-bool` keeping about 35 % of
  its time there (AWS c7i host C, scenario `medium`, eager, 1 worker, async-profiler, one session).
- LDBC q17 and q19 at SF10 stay at about 2.0x native (009 gate), carried by string payloads through joins
  (`writeStringWindow`, `commitUtf8`; 007 handover).
- Medium-cardinality dictionaries (a window whose referenced span is wide or mostly unevaluated) take the row path;
  evaluating only the referenced entries, not the referenced span, is open.
- Predicates over two string columns take the row path.
- Dictionary-string pages are pinned per run (009 proposal item).

## What Changes

- A measured prototype of a dictionary-preserving or `Utf8View` string vector from scan to filter, projection and
  hash payload (one Arrow-compatible layout; the export contract changes only through the change that owns it),
  judged at LDBC SF1 and SF10 and on the scenario string queries, with its decision record either way.
- Dictionary evaluation of the referenced entries only (a gather of the referenced indices into the evaluation
  batch), against the span rule, on a medium-cardinality workload column.

## Impact

`common` vectors, `storage` string columns, `function/strings` kernels, `processor` hash payloads, Arrow export.
