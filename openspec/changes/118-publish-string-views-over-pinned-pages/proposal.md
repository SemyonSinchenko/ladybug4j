# Proposal

Draft stub from change 104 (2026-12-24); the maintainer places it in the order table.

Depends on: 104-keep-scanned-strings-as-view-or-dictionary-vectors (in-place evaluation of byte string scan
predicates).

## Why

104 removed the copy of a string predicate column for the rows its predicate drops: a node scan evaluates
`STARTS WITH`, `ENDS WITH`, `CONTAINS`, `=` and `<>` against a literal on the stored bytes. Projected strings are
still copied value by value into offsets-and-data vectors (`Column.copyRanges`), and so are the strings of
predicates 104 does not cover (parameters, `=~`, relationship scans). The change-057 and older profiles put the
copy at up to 19-34 % of LDBC q05/q19 (which project strings) and 18 % of `str-edge-contains` (a relationship scan),
upper bounds from old trees.

## What Changes

- A bound first: the share of `copyRanges`/`copyRun` on the current tree for LDBC SF1 q05/q19 and the scenario
  string queries after 104 (async-profiler, 1 worker), and how many projected strings cross a page.
- If it pays: an Arrow `Utf8View` vector form a node scan may publish over pinned dictionary pages, with a spec
  delta to the memory and lease contract (pins retained per published batch and released with its leases, a counted
  copy for values that cross a page, export and hash payloads copying to `utf8`), and a read path in the string
  kernels. This changes AGENTS.md's memory rules, so it needs the maintainer's agreement before implementation.
- Smaller alternative, measured against it: extend 104's in-place form to relationship scans, parameters and `=~`.

## Impact

`common` vectors and memory contract, `storage` string columns and page pins, `function/strings` kernels,
`processor` consumers, Arrow export.
