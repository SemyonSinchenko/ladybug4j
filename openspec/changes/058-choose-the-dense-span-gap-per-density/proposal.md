# Proposal

Draft stub from change 037 (2026-12-17), carrying an item of the 009 draft that 037 did not take; the maintainer
places it in the order table.

Depends on: 009-fuse-decode-word-at-a-time (archived).

## Why

The dense span gap of the lazy decode is one constant (64 rows). At 1 % selectivity a gap of 16 was about 8 %
faster (009 design D8, plan `tune-009-span-gap`, tuning smoke). 009's recheck (`gate-009-hub-recheck`, c7i, four
rounds) left the 1 % hub filter at depths 1 and 4 at 1.07-1.08 of the 008 tree, the size of that gap effect.

## What Changes

- A gap chosen per batch from the codec's bit width and the batch's exact survivor density.
- Gate: the two 1 % hub queries back within noise of the 008 tree without losing the 10 % filter's 0.68-0.74,
  with a HEAD-vs-HEAD noise cell and four forks.

## Impact

`storage` scan states and `Column` lazy decode.
