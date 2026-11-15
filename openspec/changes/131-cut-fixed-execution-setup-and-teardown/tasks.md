# Tasks

## 1. Inventory

- [ ] 1.1 Split the setup, end and handshake spans into steps (JFR events or a focused harness); record the per-step table for q01, q03, q08, q09 and a one-row query in design.md.

## 2. Cuts

- [ ] 2.1 Implement the cuts the table justifies (D2 and the steps it names); tests for reuse across executions, cancellation, failure and close order.
- [ ] 2.2 Add the fixed-cost budget test (D3).

## 3. Gate

- [ ] 3.1 Add the gate profile; dry-run it; run `checkFormat`, `check`, `git diff --check`; run the gate; record the result.

## 4. Archive

- [ ] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced.
