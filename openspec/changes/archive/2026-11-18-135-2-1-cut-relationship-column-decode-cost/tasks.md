# Tasks

## 1. Attribution

- [x] 1.1 Profile the target shapes on the change 135.2 tree and measure the decode runs per stage and per neighbour list; rank the causes against native's decode of the same columns (design D1, D2).
- [x] 1.2 Record the chosen steps and the candidates not taken in `design.md` (design D3).

## 2. Steps (design D3)

- [x] 2.1 Step 1, dense row spans: ascending CSR rows with small gaps decode once per span into decode scratch and gather (`Column.scan(long[], ...)`, `decodeSpan`); differential test of every fixed-width fixture column against a decode of each row on its own (`ColumnSpanDecodeTest`).
- [x] 2.2 Step 2, adjacent lists: consecutive served lists that start where the previous one ends expand as one neighbour run when every row is kept (`RelTableScanState.expand`, `expandAdjacent`); test with short, empty and duplicated lists across batches (`CsrSyntheticExpansionTest`).
- [x] 2.3 Step 3, survivor compaction loops specialized by value width (`compactDecodedSlots`); covered by `RelScanRowFilterTest`.
- [x] 2.4 Allocation-budget test for steady-state batches whose survivors decode through spans (`ScanAllocationBudgetTest`).

## 3. Gate

- [x] 3.1 AWS gate per step against the tree before it in one session (temporal-medium a01-a03 and a06, fan-out filter cells, typed `extend`, LDBC SF0.1 and SF1); keep or revert; results in design.md.
- [x] 3.2 Run `checkFormat`, `check`, `git diff --check`.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
