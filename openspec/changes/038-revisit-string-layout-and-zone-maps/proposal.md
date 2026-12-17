# Proposal

Depends on: 009-fuse-decode-word-at-a-time (archived); 020 if the layout change touches the Arrow export contract.

Status: draft stub from change 009 (2026-12-15); the maintainer places it in the order table.

## Why

Change 009 made string order, equality and `CONTAINS` word-wise and copied short dictionary runs by word accesses,
but left the layout (offsets and data, no dictionary, no `Utf8View`; legacy 133, decided on LDBC SF0.1 with no
prototype) and the scan-side pruning as they were:

- `node-bool` (scenario `medium`, 1 worker): `copyRanges` and `copyRun` 34 % together after 009 (plan
  `attribution-009c`, AWS c7i.4xlarge): dictionary strings are copied value by value into offsets and data. Native
  compares through a 12-byte inline prefix; `Utf8View` keeps one Arrow-compatible layout with the same prefix, and a
  dictionary-preserving vector would avoid the copy.
- Dictionary-string pages are pinned per run (009 proposal item, not taken).
- LDBC q17 and q19 at SF10 stay at 2.0x native (009 gate), carried by string payloads through joins
  (`writeStringWindow`, `commitUtf8`; 007 handover); 013-2 C28 drops a functionally dependent string key, this
  change the payload cost.
- Zone maps cover integer-form columns only (legacy 126 D4: float, string and 128-bit bounds unused until their
  native format facts are verified at the tag); the scenario's DOUBLE filter scans every chunk.

## What Changes

- A measured prototype of a dictionary-preserving or `Utf8View` string vector on the scan-to-filter path, judged at
  SF1 and SF10 and on the scenario string queries; the decision record either way.
- Native format facts for float, string and 128-bit chunk statistics verified at `v0.22.1`, then zone maps over them.

## Impact

`common` vectors, `storage` string columns and statistics, `function/strings` kernels, Arrow export.
