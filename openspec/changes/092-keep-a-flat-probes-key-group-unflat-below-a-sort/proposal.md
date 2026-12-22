# Proposal

Draft stub from change 068 (2026-12-22); the maintainer places it in the order table.

Depends on: 043-cut-one-row-batch-decode-and-view-costs (opt-in rule `BatchFlatMatches`),
053-batch-hash-probes-for-memory-parallelism.

## Why

043 measured LDBC-shaped ic09's top-k reading 10.46 M one-row batches (TOP_K self time 10.8 s of the final pipeline's
28.0 s CPU; AWS c7i host C, SF1, 16 workers, one cold profiled run, indicative). 068 built an opt-in rule that keeps
an order-by's only unflat key group unflat instead of flattening it, and found that it applies to none of
LDBC-shaped ic02, ic05, ic06 and ic09: their plans (SF0.1 profile operator lists, identical with and without the
rule) carry no flatten between the last probe and TOP_K. The one FLATTEN of ic09's final pipeline sits before the
flat hash-join probe (scan of `Comment`, filter, probe, FLATTEN, probe, projection, TOP_K): the probe side is
flattened so that the flat probe reads one tuple at a time, and with about one match per tuple every batch that
reaches TOP_K holds one row. At SF1 `BatchFlatMatches` with 068's rule measured the same as `BatchFlatMatches`
alone (ic09 0.552 and 0.550 of the default at 1 worker, 0.562 and 0.572 at 4; AWS r7i host R, 4 rounds).

## What Changes

- Attribute ic09's final pipeline on the current tree with `BatchFlatMatches` on: flatten, flat probe and TOP_K
  shares, batch sizes reaching TOP_K.
- Candidate: probe an unflat probe-side group whose tuples have at most a few matches each without flattening it
  first (a batched probe emitting one output row per match with the probe-side row repeated), so the sort reads
  full batches; compare with leaving the flatten and batching only TOP_K's input.
- Gate: ic09 and the LDBC-shaped set at 1 and 4 workers with the rule on and off, a HEAD-vs-HEAD noise cell, four
  forks; LSQB and LDBC regression sets unchanged within noise.

## Impact

`planner` (flatten placement), `processor` (hash-join probe, order-by sink).
