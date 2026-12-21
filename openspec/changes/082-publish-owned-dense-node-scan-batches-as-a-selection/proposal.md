# Proposal

Draft stub from change 060 (2026-12-20); the maintainer places it in the order table.

Depends on: 060-own-node-scan-predicates-by-estimated-pass-fraction.

## Why

060 lets a node scan that decodes columns its predicates do not read own them only when the statistics estimate a
pass fraction below a threshold. Otherwise the predicates stay sampled: after sampling stops, the scan decodes every
column contiguously and the filter above publishes a selection, while an owned predicate compacts its slots after
each stage and decodes the other columns at the survivors (span window plus gather). The rule depends on an estimate,
so a predicate with a default selectivity, or a skewed column whose range share misleads, keeps the sampled form or
pays the gather at a high pass fraction (the 037 own-all prototype: 1.21-1.25x at about 90 % kept).

## What Changes

- Let an owned node scan choose per batch, from the exact survivor count of its stages, between compacting to the
  survivors and decoding the remaining columns contiguously over the window while publishing an indexed selection of
  the survivors; then every node scan whose sources apply the row filter may own its predicates.
- Needs the storage scan to publish a non-`ALL` selection, the predicate slots of later stages aligned with the
  window, and the selection kept in its produced form by the operators above.
- Gate: the 060 ladder (`node-pass-*`) at or below the better of owned and sampled at every step, and the count-only
  node queries within noise, at 1 and 8 workers, with a HEAD-vs-HEAD noise cell and four rounds.

## Impact

`storage` chunked node group decode and scan publication; `processor` node scan.
