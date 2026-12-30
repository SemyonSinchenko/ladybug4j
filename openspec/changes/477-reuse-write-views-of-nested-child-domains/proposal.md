# Proposal: Reuse write views of nested child domains

Status: draft stub, from change 460 (2026-12-30); not implemented; unplaced.

## Why

The shared list and struct readers (`storage.ListColumn`, `storage.StructColumn`) decode a nested
column run by run: each run of consecutive positions reads its element range or its field values
through `Column.scanRange` on the child vector. When that child is a STRING column (a `STRING[]`,
a struct field, a map key or value, a union member), `Column.scanStrings` opens a write view of the
child twice per run (`openOutput`, then the write view in `copyStrings`). A child vector has no
`DataChunkState`, and `ValueVector.checkedView` returns a fresh `VectorView` for every vector
without one ("stores and child domains may be read by several workers"), so each run allocates one
or two view objects.

Dense morsels have few runs, so node scans stay inside their schema-sized shell allowance. Scattered
positions break that: change 460 made nested relationship properties decodable, and a relationship
scan's rows come in one run per bound node's list, mostly one or two rows long. Measured on the
laptop container (allocation-budget task, warmed, `nested-rel-db`, one batch of about 120 versus
about 1,200 rows over odd bound nodes), per batch:

| projection | ~120 rows | ~1,200 rows |
|---|---|---|
| `STRUCT(a INT64, b STRING)` | 3,168 B | 29,232 B |
| `STRING[]` | 2,016 B | 17,856 B |
| `MAP(STRING, INT64)` | 5,664 B | 53,184 B |
| `UNION(x INT64, y STRING)` | 3,072 B | 29,088 B |
| `STRUCT(STRUCT(INT64, STRING), INT64[2], STRING[])` | 13,392 B | 126,336 B |
| `DOUBLE[3]`, `INT64[]` | 144 B | 144 B |

JFR allocation samples name `ValueVector.checkedView` under `Column.scanStrings` (via `openOutput`
and `copyStrings`), reached from `ListColumn.decodeElements` and the struct field reads. Node scans
reach the same path under semi-masked or visibility-filtered scattered selections.

This breaks the AGENTS.md hot-path rule (no object per row) for nested properties with string leaves.

## What Changes (candidate)

One of, decided by measurement:

1. Reuse a write-view shell for child-domain vectors (`adoptedAsChild`) on the direct
   `openWriteView` path only. A batch's child domains have one producer, but the nested parent
   view's child views must stay separate objects, because the list reader holds them while it
   decodes elements.
2. Or decode a struct field's or list's runs of one segment with one `scanAt` over gathered
   positions per batch instead of one `scanRange` per run, which also amortizes the string
   dictionary work.

## Gate

An allocation-budget test over `nested-rel-db` with every nested column at scattered rows (the
`RelNestedScanFixtureTest` shape, string-bearing columns included) holds the helper tolerance
between 120 and 1,200 rows per batch, and the node struct-scan memory tests still pass.

## Scope

common (vector views) or storage (list and struct readers).
