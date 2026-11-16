# Design

## Context

Change 132 F5 and X1. The tail is written eagerly so that no reader of any window sees a decreasing
offset; the raw segment is handed to views, auxiliary appenders and export, which read it directly.

## Decisions

### D1. Fill on exposure, not on append

The vector keeps `utf8FilledEnd`, the first entry the appends have not written. Exposing a window
whose end entry is past it fills the gap with the cursor before returning the segment. Appends and
commits write only their rows' entries.

### D2. Gate

The q17 primary-key lookup path and LDBC SF0.1 at one worker, the 132 tree against this change;
accept when q17 moves and nothing is slower beyond the noise rule.

## Result (2026-11-16): measured and reverted

Implemented as D1 (`NullTracking.utf8FilledEnd`; views, single-value reads and the append check fill
on exposure; appends refresh only the exposed span after their rows; resets zero only the filled
entries; raw accessors, adoption and growth fill everything) with five unit tests. Gate on AWS c7i,
LDBC SF0.1, the 132 tree against this change, rows equal everywhere: one worker 0.975 on medians,
1.006 on minimums, q17 1.03; four workers 1.006 on medians, 0.99 on minimums; q17 alone, three rounds
of two forks: medians 6.1-7.1 ms against 6.85-7.7 ms, minimums too noisy to separate.

The re-profile of q17 names why it does not move: `MemorySizes.checkedMultiply` from the fill loops
is 15.1 % of its samples and the reset's zeroing 10.5 %. The primary-key lookup copies each value into
a flat output vector whose window is the whole row domain of its input (2,048 rows), and every view of
that window exposes all 2,049 entries, so the lazy fill still rewrites about 2,048 entries per row,
only later, and the reset still zeroes them. The cost is the domain-wide window of a single flat
value, not the eager tail. The mechanism lost its gate and is reverted; no spec delta is synced.

Follow-up scope, left to the maintainer: write a flat single value without a domain-wide offsets
window (for example a window of the one selected row), which needs a decision on how readers index
flat vectors.
