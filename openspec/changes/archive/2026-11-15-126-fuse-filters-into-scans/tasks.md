# Tasks

## 1. Scan predicates

- [x] 1.1 Storage: `ScanRowFilter` and late materialization in the chunked-group scan (D2) and the rel scan (D5); decode counters and the dropped-row counter; unit tests over in-memory and fixture tables (all rows pass, none pass, some pass, strings, nulls, semi-mask with predicates).
- [x] 1.2 Processor: choose scan predicates at physical mapping (D1), order them cheap-first (D3), evaluate them per worker; `EXPLAIN` text (D6); golden updates.
- [x] 1.3 Differential tests: results with scan predicates equal results without them over LDBC SF0.1 queries and typed filter shapes; error order unchanged when a filter may raise; allocation-budget test for a scan with predicates.

## 2. Gate and archive

- [x] 2.1 Gate profile `gate-126` in the kit; dry-run it; run `checkFormat`, `check`, `git diff --check`.
- [x] 2.2 Run the gate (D7) on instance A; record the result and the decision in design.md.
- [x] 2.3 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the deltas synced.
