# Design

## Context

- The 124.10 fan-out fit (instance B, 1 worker): t(d) = a + c * n_d with n_d = 2^20 / d bound nodes;
  c = 610-857 ns (interpreted), 623-837 ns (eager), native 56-64 ns; at 4 workers 181-245 ns against
  16-18 ns. The rest term a (scan of 1.4 M sources plus 2^20 edges) is 20-30 ms against 3-9 ms native.
- The JFR view of typed `medium` `es-extend` (124.10 `recordings-b`): `Validity.fillRange` 24.6 % of
  samples, `ValueVector.view` 6 %, `RelTableScanState.next` 5.3 %, `Column$Segment.valuesPerPage`
  4.6 %, `checkBounds` 4.3 %, `PagePins.endWindow` 3.5 %; allocation 98.72 % `VectorView` from
  `ValueVector.checkedView`.
- The CSR scan already implements packed output for many parents (spec `storage/native-csr-scan`,
  "Packed one-hop expansion", "Parent positions and packed output"); downstream operators already
  consume packed descriptors because every extend batch publishes one, today with one parent.

## Decisions

### D1. Reset tracks the written range

A vector keeps the end of the validity range written since its last reset (the existing
`allValidEnd` and `mayHaveNulls` bookkeeping, extended to a dirty end). `resetForReuse` fills validity
only up to that end and clears only the publication tail it touched. A vector the batch did not write
costs a few field stores. UTF-8 and nested resets follow the same rule for offsets.

### D2. Reusable view shells

`ValueVector.view()` returns the vector's own view shell, refilled with base, count, segments and
flags when the vector changed since the last request (a modification counter), and returned unchanged
otherwise. A caller may not keep a view across a mutation of its vector; this already holds by
contract ("Validated batch views": one view per batch). Write views (`openWriteView`) reuse a second
shell per vector. Nested views reuse the existing child-view array. Generation, open-state and bounds
checks still run whenever the shell is refilled.

### D3. Profile accounting

`SelectionEdits.tupleCount` walks the chunk state. For a chunk with one domain and no multiplicity the
count is the selected count; that case returns without the walk. Factorized chunks keep the walk.
`OUTPUT_ROWS` values stay equal (tests compare both paths).

### D4. Packed expansion from the operator

`ScanRelTable` stops flattening its bound input. For an unflat bound chunk it:
1. groups the selected bound positions by bound table (one selection per relationship scan whose
   bound table matches, built in reusable scratch; no copy of IDs);
2. passes each selection to `RelTableScanState.init`, which already serves parents in order, packs
   them into batches of at most 2,048 children, and resumes inside long lists;
3. drops null bound IDs (optional match) from the selection, as native skips them;
4. keeps multiplicity and semi-mask handling as today, per parent.

A flat bound chunk keeps the current path. The output batch's parent slices refer to the bound chunk's
domain, so factorization is preserved; consumers that need flat rows already flatten through the
packed descriptor. Row order equals the row-by-row reference expansion of the bound nodes in their
selection order (spec "Flattened equivalence").

### D5. Budgets

Per bound node: zero heap objects. Per output batch: a small documented constant (shells only), equal
for full and one-row batches. The existing "CSR steady-state allocation budget" stays.

### D6. AWS gate `gate-124-12` (at most 60 minutes)

One instance, profile bound 60 minutes. Base: the 124.11 tree; change: HEAD; native once.

| Cell | Content | Minutes |
|---|---|---|
| build | jars, fan-out ladder if absent | 10 |
| fanout | ladder, interpreted, 1 and 4 workers, base and change interleaved, native | 20 |
| typed | types-small core extend shapes, 1 worker, base and change | 10 |
| ldbc | SF0.1 1 and 4 workers, base and change | 17 |
| closing | calibration | 3 |

Accept: ns per bound node at 1 worker at most 300 (from 610-860); no LDBC SF0.1 query slower than the
base by more than the noise rule; every result equal to native.

## Risks

- **Ordering or multiplicity changes** -> flattened-equivalence tests on every extend shape the planner
  produces, LDBC fragment equivalence, and the coverage comparison with native.
- **Downstream operators assume one parent per extend batch** -> audit consumers of packed descriptors;
  tests with many parents per batch for filter, projection, aggregate, hash-join probe, and limit.
- **View reuse hides a stale view** -> the modification counter refills the shell; a test mutates a
  vector after obtaining a view and checks the next request sees the change.
