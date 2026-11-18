# Tasks

## 1. Attribution

- [x] 1.1 Complete the offline analysis of change 135's extend and group recordings; write D1 with the ranked causes and their shares.
- [x] 1.2 Present D1 to the maintainer and record the chosen steps and the target (D3); answers in design D6.

## 2. Steps

- [x] 2.1 Implement each chosen step with its tests (results, allocation budget for touched hot paths); design D4:
  - [x] 2.1.1 Step 1, range selection on a chunk: `SelectionVector.declareRange`, `DataChunk.selectRange`, `SavedSelection` and `SelectionEdits` keep `ALL(start, count)`; `RangeSelectionTest`, `SelectionEditsRangeTest`, `SavedSelectionTest` updated.
  - [x] 2.1.2 Range-selection conformance: `TestPlans.NumberSource` emits every fitting `ALL` batch as `ALL(shift, rows)` over garbage-prefixed vectors when `LADYBUG4J_TEST_RANGE_SHIFT` is set; the whole processor suite passes with shift 17 (`RangeShiftSwitchTest` proves the switch reached the test JVM). Step 3 adds end-to-end differential tests through real extend producers.
  - [x] 2.1.3 Step 2, in-place flatten of the bound group in `ScanRelTable` (approved, design D6): `PhysicalMapper.extend` fuses the bound-group `Flatten`; `ScanRelTable(flattensBound)`; goldens regenerated (only FLATTEN removals, `flatBound`, renumbering); tests updated where they looked up FLATTEN.
  - [x] 2.1.4 Step 3, one storage batch per window, each bound node served as a range (approved, design D6): `BoundCapture`, `servedParentAt`/`prefixOffsetAt`, windowed serving in `ScanRelTable`; `ExtendWindowDifferentialTest` (9 cases) and `BenchmarkFragmentEquivalenceTest` green; `es-extend` re-measured in the gate.
  - [x] 2.1.5 Step 4 (E5), per-edge fast path in `RelTableScanState.expandRun`; `CsrFastPathDifferentialTest`.
- [x] 2.2 Record instructions per bound node and per edge for Ladybug4j and native (spec delta) in the kit.

## 3. Gate

- [x] 3.1 Run the D2 gate per step on AWS; keep or revert; record each result in design.md (D5: steps 1+4 and 2+3 gated, all kept).
- [x] 3.2 Run `checkFormat`, `check`, `git diff --check`.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
