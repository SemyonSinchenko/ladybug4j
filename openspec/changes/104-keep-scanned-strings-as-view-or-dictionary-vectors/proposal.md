# Proposal

Draft stub from change 089 (2026-12-23); the maintainer places it in the order table.

Depends on: 089-keep-strings-as-dictionary-or-view-vectors (referenced-entry dictionary evaluation).

## Why

Strings a node scan reads are copied value by value into offsets and data before any consumer sees them. Existing
CPU profiles bound what a layout that does not copy could remove (inclusive async-profiler samples of stacks through
`copyRanges`, `copyRun`, `writeDenseRanges`, `writeStringWindow` or `commitUtf8`, counted once per stack):

| Profile | Scope | Share |
|---|---|---|
| `str-prefix-unique` | laptop, change-057 jar, scenario `medium`, interpreted, 1 worker, 1 ms CPU sampling, one session | 26 % |
| `str-contains-unique` | same | 21 % |
| `str-edge-contains` | same | 18 % |
| `str-eq-utf8` | AWS c7i, change-009 tree, scenario `medium`, interpreted, 1 worker | 60 % |
| LDBC q05 | AWS bench host, change-013 tree, 1 worker, 15 s warm sample (scale not recorded) | 19 % |
| LDBC q19 | AWS c7i, change-005 tree, SF10, interpreted, 1 worker | 34 % |

In the change-057 profiles almost all of it is `scanStrings` → `copyStrings` → `copyRanges` (the predicate column
copied into the scan's output vector, 18–21 %), the rest `resolveDenseRanges` → `writeDenseRanges`. `writeStringWindow`
and `commitUtf8` stay below 1 % at 1 worker. The older profiles predate later string work and overstate today's share.

The bound is an upper bound: a `Utf8View` vector still writes 16 bytes per row and needs the referenced pages kept
readable for the vector's lifetime, and a dictionary-preserving vector still writes one index per row; neither removes
the copy where a consumer needs contiguous bytes (hash payloads, Arrow export of `utf8`). A fair prototype could keep
most of the scan-side copy share on string-filter and string-projection queries, so the idea is open.

## What Changes

- A measured prototype of one string vector layout that a node scan can publish without copying the value bytes
  (`Utf8View` over retained dictionary-data pages, or index plus shared dictionary), consumed by filter and projection
  kernels, with a counted copy wherever a consumer needs contiguous `utf8` (hash payloads, export).
- Its page lifetime: pins taken per published batch, not per run, released with the batch's leases; the memory and
  lease contract for a vector that borrows page bytes.
- A gate at LDBC SF1 and SF10 and on the scenario string queries against native and the same tree, with the
  decision record either way.

## Impact

`common` vectors, `storage` string columns and page pins, `function/strings` kernels, `processor` hash payloads,
Arrow export (only through the change that owns its contract).
