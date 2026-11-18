# Design

## Context

Change 135 recordings for the typed `group` shape (per-shape async-profiler and `perf stat`,
per-query JIT recordings and compilation logs, native `PROFILE` and `perf record`); the analysis in
change 135.1's design D1 and `.agents-memory/135/analysis/extend-group.md` (scratch).

## Decisions

### D1. Attribution on the current tree

Re-measured on 2026-11-18 at `HEAD` (after changes 135.1-135.2.1, which did not touch grouping):
async-profiler CPU samples of the query thread over the measured window, typed `small` (1 million
rows, 100 groups of the `INT8` key `bucket`), one worker, interpreted, laptop (attribution only).

| Category, share of samples | `u8-group` max | `i64-group` sum | `f-group` min, max | `b-group` count |
|---|---:|---:|---:|---:|
| Key compare: stored-key null check (`RowBuffer.isNull`) | 21.3 | 22.5 | 18.1 | 25.5 |
| Key compare: handle to chunk (`WorkerPartitions.chunkOf`) | 12.6 | 12.8 | 10.1 | 15.2 |
| Key compare: value compare and type switch | 8.7 | 8.8 | 6.8 | 10.2 |
| Directory probe loop | 9.2 | 9.7 | 7.9 | 11.0 |
| Entry locate per row (`AggregateEntries.set`) | 7.9 | 7.7 | 5.8 | 9.0 |
| Aggregate update | 20.2 | 13.0 | 33.6 | 4.9 |
| Key hashing and prepare | 3.9 | 3.9 | 3.2 | 4.6 |
| Input scan | 10.9 | 16.0 | 9.9 | 13.7 |

The causes of change 135 stand: G1 (key compare, 41-51 %), G2 (update, 5-34 %), G3 (locate, 6-9
%). The compare reads, per probed row, the stored entry's validity for a key column that holds
no null, walks partition and chunk lists (`ArrayList`), switches on the key type and pays the
memory-segment checks of four reads that C2 cannot hoist, because each reads a segment from a
field of a different object.

### D2. Steps

1. **Key words in the directory (G1).** When every key is integer-like (`BOOL`, the signed and
   unsigned integers, `INT128`, `UINT128`, `INTERNAL_ID`) and the keys fit two 64-bit words, the
   worker's insert-or-find directory keeps each entry's key words next to its handle, written
   from the probe when the entry is inserted. A call whose key views hold no null (an exact batch
   fact, read once per call) loads the tuples' key words into a reusable array, one type switch
   per key, and compares words; it never reads the stored entry. Calls with nulls keep the stored
   compare and still write words. An entry with a null key sets bit 47 of its directory word and
   never matches a word compare: its value bytes are whatever the vector held, so they can equal
   a later key (the differential test makes that case). Growing the directory copies the words
   and restores the mark from the stored validity. Floating keys keep the stored compare, since
   they compare by value (`0.0 = -0.0`). The directory grows by the words: at the default initial
   1,024 slots, one key word makes 16 KiB of 12 KiB, which the allocator rounded to 16 KiB
   already.
2. **Entry slots and the seen bit (G3, G2).** `AggregateEntries` points each entry at a slot,
   and a slot holds the region, base, capacity and string store of one state area. The sink's
   `locateAll` gives the entries of one chunk one slot per call, so locating an entry stores an
   `int` and a `long` and no reference (the per-row `locate` stored two references and three
   longs). `set` keeps one slot per entry for the other callers. The update kernels set an
   entry's seen bit only when it is not set yet, instead of rewriting it on every row.

Candidates not taken: a per-type update method split for inlining (the compilation logs of
change 135 show `offerEach` out of line only at its per-batch call; its per-row callees inline);
a flat state address per entry (would store a raw address or a reference per row).

### D3. Gate

Each step is measured on AWS against the tree before it in one session, interleaved, two rounds,
with the noise rule of change 135.2.1 D4: one worker on typed `medium` (10 million rows) and
`large` (50 million rows) over ten `group` queries (`b`, `i64`, `u8`, `u32`, `f`, `i128`,
`i64n` with nulls, `dt`, `ss` and `sl` strings); seven workers on `medium`; LDBC SF0.1 and SF1
for regressions; instructions per input row of base, head and native on `medium`. A step is kept
when it lowers the `group` medians beyond noise; otherwise it is reverted and recorded.

### D4. Target

Set by the maintainer; the analysis suggests typed `group` at most 1.7x native.

### D5. Gate results (AWS, 2026-11-18)

Three `c7i.4xlarge` hosts, Ladybug4j interpreted, jars built from the trees on the laptop
(sha256 recorded with the session data): A typed `medium` (two rounds, base / step 1 / steps 1-2
in reversed orders), seven workers, instruction counts and LDBC SF0.1; B typed `large` (two
rounds) and LDBC SF1; C native on typed `medium` and a second-host round of base against steps
1-2. Medians of the measured executions, ratio to the base tree (`HEAD` 6bd8b34b); checksums equal
in every cell.

| Query (input rows) | `medium` 1 worker, step 1 | steps 1-2 | `large` 1 worker, step 1 | steps 1-2 | `medium` 7 workers, steps 1-2 |
|---|---|---|---|---|---|
| `b-group` count | 0.61 / 0.55 | 0.49 / 0.55 | 0.55 / 0.58 | 0.55 / 0.47 | 0.48 |
| `i64-group` sum | 0.59 / 0.58 | 0.53 / 0.59 | 0.54 / 0.61 | 0.58 / 0.56 | 0.52 |
| `u8-group` max | 0.67 / 0.67 | 0.54 / 0.54 | 0.66 / 0.59 | 0.48 / 0.54 | 0.48 |
| `u32-group` max | 0.71 / 0.67 | 0.56 / 0.54 | 0.63 / 0.67 | 0.53 / 0.56 | 0.48 |
| `i128-group` sum | 0.75 / 0.69 | 0.68 / 0.60 | 0.67 / 0.75 | 0.66 / 0.60 | 0.63 |
| `f-group` min, max | 0.72 / 0.74 | 0.58 / 0.56 | 0.63 / 0.74 | 0.56 / 0.57 | 0.56 |
| `i64n-group` sum, nulls | 0.61 / 0.60 | 0.55 / 0.62 | 0.53 / 0.65 | 0.57 / 0.60 | 0.55 |
| `dt-group` max | 0.62 / 0.62 | 0.55 / 0.55 | 0.67 / 0.67 | 0.49 / 0.53 | 0.48 |
| `ss-group` max string | 0.78 / 0.80 | 0.75 / 0.71 | 0.77 / 0.82 | 0.74 / 0.75 | 0.66 |
| `sl-group` max string | 0.85 / 0.84 | 0.77 / 0.79 | 0.82 / 0.84 | 0.79 / 0.76 | 0.79 |
| Geomean | 0.685 / 0.671 | 0.593 / 0.601 | 0.641 / - | 0.586 / - | 0.556 |

Step 2 over step 1 on `large`: geomean 0.916 and 0.856 in the two rounds (the first round's
`i64-group` and `i64n-group` at 1.08-1.09 came back at 0.91-0.93). Host C, base against steps 1-2:
geomeans 0.582 and 0.597. The string-key shapes gain least: their keys keep the stored compare,
so only step 2 and the cheaper probe loop reach them.

**Against native (host C, `medium`, one worker, both rounds averaged).** Native per input row: 15
ns (`b`), 29 (`i64`), 15 (`u8`, `u32`, `dt`), 90 (`i128`), 19 (`f`), 29 (`i64n`), 67 (`ss`), 54
(`sl`). Ladybug4j / native, base then steps 1-2: `b` 2.74 -> 1.42, `i64` 1.64 -> 0.93, `u8` 3.39 ->
1.76, `u32` 3.36 -> 1.57, `i128` 0.69 -> 0.46, `f` 3.23 -> 1.88, `i64n` 1.73 -> 1.05, `dt` 3.43 ->
1.88, `ss` 1.15 -> 0.84, `sl` 1.74 -> 1.32; geomean 2.06 -> 1.21. The D4 suggestion (at most
1.7x) holds for `b` and `u32` and is missed by `u8`, `f` and `dt` (1.76-1.88).

**Instructions per input row (host A, `medium`, one worker, measured executions only).**

| Query | Native (IPC) | Base (IPC) | Steps 1-2 (IPC) | Steps 1-2 / native |
|---|---:|---:|---:|---:|
| `b-group` | 219 (4.34) | 593 (4.41) | 423 (5.69) | 1.93 |
| `i64-group` | 299 (3.14) | 689 (4.46) | 516 (5.57) | 1.72 |
| `u8-group` | 210 (4.37) | 747 (4.66) | 487 (5.64) | 2.31 |
| `u32-group` | 211 (4.28) | 759 (4.68) | 434 (5.51) | 2.06 |
| `i128-group` | 690 (2.34) | 858 (4.27) | 681 (4.93) | 0.99 |
| `f-group` | 260 (4.19) | 959 (4.90) | 657 (5.79) | 2.53 |
| `i64n-group` | 298 (3.15) | 701 (4.41) | 525 (5.36) | 1.76 |
| `dt-group` | 218 (4.43) | 781 (4.70) | 521 (5.60) | 2.40 |
| `ss-group` | 495 (2.30) | 1,325 (5.21) | 1,040 (5.87) | 2.10 |
| `sl-group` | 833 (4.83) | 1,403 (4.66) | 1,164 (4.98) | 1.40 |

The steps remove 17-43 % of the instructions per row and raise IPC from about 4.5 to 5.6:
Ladybug4j still runs more instructions than native, at a higher rate.

**Remaining time (laptop profile of steps 1-2, `u8-group`).** Directory probe loop 33 % (hash
load, word compare, handle load), aggregate update 22 %, input scan 20 %, `locateAll` 15 %, hash
and prepare 7 %; in `f-group` the update is 40 %, a quarter of it the two seen-bit reads of `min`
and `max`.

**LDBC.** SF1 (host B, one round, base then steps 1-2): geomean 0.984 over 30 queries. The
queries above 1.05 that group or count distinct values (`q12`, `q13`, `q30`) and the control
`q20` (no grouping) were re-run interleaved, two forks, four alternating rounds: minimum ratios
0.93-1.04 (`q30`), 0.99-1.07 (`q13`), 0.97-1.08 (`q12`) and 0.89-1.07 (`q20`); the medians are
bimodal across forks (`q13` 2.20 then 1.05). SF0.1 (host A): geomean 1.076 in the first round
(`q17` 2.40 and `q19` 2.60 with equal or near minimums, `q09`, which does not group, 1.42) and
1.038 in the second. A re-check of nine queries (the DISTINCT and grouping ones and three
controls without grouping), one fork, four alternating rounds: geomean 0.998 of the medians and
0.994 of the minimums, every query within 0.90-1.04 except the control `q09` (0.895), with swings
of 0.5-1.4 between rounds in both directions. Noise; checksums equal everywhere.

**Decision.** Both steps are kept.
