# Design

## Context

- Change 135.10's profiles (typed `medium`, interpreted, one worker; LDBC SF1 from change 135).
- The hot-path rules: validate once per batch, then loop raw over final local copies of the
  segments; no field, governor or entry access per row.

## D1. What the per-value checks are (analysis)

### Aggregate update without grouping

`AggregateFunction.updateAll` routes `MIN`/`MAX` to `offerAll`, which offered every selected row to
the one entry through `offer<Type>`. Each offer:
- read the entry's seen bit (`bit`: `AggregateEntries.region` and `column`, then a byte from the
  state segment);
- read the stored value through the same lookups;
- wrote the value and the bit when the row won.

`VectorView`'s `data`, `base` and validity are mutable fields (a batch vector refills its shell),
so every `getX(row)` reloaded them. C2 kept a session and bounds check per access. That is the
13-21 % (`bit`), 15-16 % (`checkValidStateRaw`) and 12-17 % (`column`/`region`) of the change
135.10 profiles.

`SUM` over integers already folds the batch into a local total, but its rows were read through
`VectorView.getX`. `SUM` and `AVG` over `FLOAT` and `DOUBLE` went to the entry per row
(`addFloating`), because native adds floating values row by row.

### String payload gather (q19)

A local profile of q19 (LDBC SF0.1, current tree, laptop) put `TableColumnGather.writeStrings` at
25 % of the measured window. Change 135 measured 54 % at SF1. In change 135's profile the
`unsafe_setmemory` it showed beside the gather came from validity resets of reused vectors and from
the relationship scan, not from the gather; it is out of scope.

Re-profiling after a first step (segments cached per chunk, `commitUtf8` on a local segment) moved
q19 only 2 %. 16 of the gather's 27 % was then the end-offset write for every row of the output
window, matched or not, with a segment check per write: the window loop also called
`MemorySegment.copy`, so C2 could not hoist the checks. A second step writes the unmatched rows'
offsets in loops without calls.

## D2. Decisions

- **One-entry `MIN`/`MAX`:** the entry's stored value and seen bit go into locals once per batch.
  Every valid row runs the same replace-if-better step a single offer runs, in row order, and the
  entry is written once when a row won.
  - A plain batch reduction (best of the batch, offered once) is not used: native's floating
    `MIN`/`MAX` NaN rule ("a NaN candidate wins every `MIN`, a stored NaN loses to the next
    candidate") is not transitive, so it can differ.
  - Strings track the best row as a position of the argument. Rows are compared with the stored
    string until one beats it, then with that row; the string is stored once.
  - The argument is read through local copies of `data`, `base` and validity.
- **Floating `SUM`/`AVG`:** the entry's sum is read once, every row is added in row order exactly as
  `addFloating` adds it, and the sum, seen bit or count are written once. The result is the same
  bit for bit.
- **Integer `SUM`:** the loops read the argument through local segment copies.
- **`INT128` and the grouped path (`offerEach`, `sumEach`):** unchanged. The grouped path's entry
  differs per row and is change 135.13's.
- **Gather:**
  - a stored chunk's offsets, bytes and validity are looked up once per run of refs in the same
    chunk;
  - the unmatched rows before, between and after matches get their end offsets in loops without
    calls;
  - `ValueVector.commitUtf8` validates and extends the offsets through a local segment copy, with
    the row bound checked once.
- **Not done:** zeroing only unwritten bytes (the zeroing is not in the gather, see D1).

## D3. JIT guard (not extended)

`HotLoopJitTest`'s 16 KB bound for loop methods does not fit the new string loops. Their C2 versions
inline the JDK's bulk copy and the string compare:
- `TableColumnGather.writeStringWindow`: 32 KB normal version, 4.8 KB OSR version;
- `AggregateFunction.offerStrings`: 16-21 KB.

The guard's queries do not drive the fixed-width batch loops (`offerAll` reached C2 at 1 KB). The
bound guards against large on-stack-replacement versions shaped by an early profile, which these are
not. The guard's watched methods are unchanged, and these sizes are recorded here.

## Results

### Local smoke (laptop, one worker, one fork; indicative only)

Typed `small`, aggregation, interpreted, median before -> after; checksums equal:

| query | before -> after (ms) | ratio |
|---|---|---|
| i32-agg | 12.85 -> 6.02 | 0.47 |
| i64-agg | 13.23 -> 6.08 | 0.46 |
| u8-agg | 10.15 -> 3.65 | 0.36 |
| d-agg | 12.64 -> 5.99 | 0.47 |
| dt-agg | 11.48 -> 4.81 | 0.42 |
| ts-agg | 11.46 -> 4.70 | 0.41 |
| ss-agg | 41.78 -> 26.82 | 0.64 |

LDBC SF0.1, interpreted:
- q19: 1455 -> 1141 us (0.78); the gather's share of q19 fell from 25 % to 10 %. The remaining
  10 % is `commitUtf8`'s offset check and the copies.
- q01, q03, q05: 0.98-1.03.
- q12: 0.72, which is within its known fork states (change 135.6.2), not attributed to this change.

### AWS gate (2026-11-19)

Setup: AWS c7i.4xlarge x 3, 19:28-21:40 UTC, the change 135.10 kit (`rebaseline.py`, steady-state
windows, native and interpreted interleaved per host). All phases finished with no skipped cell and
stable calibrations. "Before" is change 135.10's session, the same kit and hosts on the tree without
this change (another session, so context, not a same-session pair).

Ratios to native (Ladybug4j interpreted / native, warm medians, geometric mean):

| cell | workers | before | after |
|---|---:|---:|---:|
| typed `medium` aggregation (8 queries) | 1 | 2.69 | **1.13** |
| typed `medium`, all 62 queries | 1 | 1.60 | 1.37 |
| LDBC SF0.1 | 1 / 4 | 1.47 / 0.73 | 1.44 / 0.72 |
| LDBC SF1 | 1 / 4 | 1.66 / 1.08 | 1.62 / 1.04 |
| q19 at SF1 | 1 / 4 | 4.73 / 5.90 | **2.45** / 2.97 |
| q19 at SF0.1 | 1 / 4 | 1.58 / 1.40 | 1.30 / 1.12 |

Typed aggregation per query, before -> after:
- `u8` 7.98 -> 2.42;
- `dt` 6.74 -> 2.18;
- `ts` 5.65 -> 1.88;
- `d` 3.32 -> 1.45;
- `i32` 1.63 -> 0.60;
- `i64` 1.56 -> 0.61;
- `sl` 1.29 -> 1.08;
- `ss` 0.83 -> 0.46.

The other typed shapes moved by 3-9 % (filter-10 2.26 -> 2.08, scan 1.58 -> 1.47, grouping 1.32 ->
1.23, top-k 2.87 -> 2.73, distinct and extend unchanged). That is the order of the drift between
sessions; this change does not touch their loops.

Both targets are met: aggregation at most 1.5x native (1.13) and q19 at most 2.5x at SF1 (2.45).
The remaining aggregation gap is in `u8`, `dt` and `ts` (1.9-2.4x). Instructions per input value
were not measured; the gate's ratios and profiles replace them (task 4.1).

Profiles after the change (typed `medium`, same kit):
- The update loop's share fell from 56-83 % to 32-58 %.
- The session and bounds checks no longer appear among the top self frames.
- In `u8-agg` the self time is the loop itself (`offerAll` 40 %) and `SelectionCursor.next`
  (22 %), which fills the batch's position array before the update; for an `ALL` selection that
  array is not needed. This is a lead for change 135.13, outside this change.
