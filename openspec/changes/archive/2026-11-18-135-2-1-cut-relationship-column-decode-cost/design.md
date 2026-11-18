# Design

## Context

The proposal was written from change 135.2's attribution (its design D2), taken on the change
135.1 tree. Change 135.2 then kept survivor compaction and owned extend predicates, which moved
the costs. This design starts from the change 135.2 tree (committed as `6e8f2659`).

## Decisions

### D1. Attribution on the change 135.2 tree (2026-11-18)

Laptop, one worker, interpreted mode, async-profiler CPU samples over each profiled fork's
measured window (20 s); temporal-small (1,003,650 edges), fan-out, and types-small (4,000,000
edges over 1,000,000 nodes) databases. The laptop is used for attribution only; shares, not times,
carry over to AWS.

Inclusive shares of the query thread's samples:

| Query | Median | Column decode at rows (`Column.scan`) | Neighbour decode (`expand` → `decodeValuesInto`) | Predicate evaluation | Survivor compaction |
|---|---|---|---|---|---|
| temporal `a01` 1 % window, amount threshold | 34.7 ms | 41.1 % | 10.5 % | 16.9 % | 2.5 % (self) |
| temporal `a02` 10 % window, count | 22.7 ms | 7.5 % | 17.7 % | 14.0 % | 2.0 % (self) |
| fan-out `d1024-filter-10` | 7.7 ms | 19.0 % | 14.5 % | 29.5 % | 1.1 % (self) |
| typed `ew-extend` (after step 1) | 105.5 ms | 8.0 % | 25.3 % | 8.9 % | 0.3 % |
| fan-out `d0016-filter-10` (after step 1) | 18.5 ms | 12.9 % | 22.1 % | 12.8 % | 0.6 % |

Inside `a01`'s column decode the codec's whole-chunk unpack (`BlockUnpack`) is 4.7 %; the rest is
per-run work: the codec's per-value head and tail path for runs shorter than a 32-value chunk
(8.0 %), null decode with its own page pin (9.0 %), page pins and their lookup (7.8 %), the
per-run page-geometry divisions (`valuesPerPage`, 4.3 %), the codec's bounds check (1.2 %) and
the run detection itself (4.7 %).

Run lengths, counted with a temporary probe over a few runs of each query:

| Query | Column | Runs | Values | Values per run | Runs of one value |
|---|---|---|---|---|---|
| `a01` | `amount` (stage 1) | 5,094 | 9,032,850 | 1,773 | 0 |
| `a01` | `ts` (stage 2, at stage-1 survivors) | 2,246,580 | 4,851,387 | 2.2 | 1,040,994 |
| `a02` | `ts` | 4,528 | 8,029,200 | 1,773 | 0 |
| `d1024-filter-10` | `weight` | 13,312 | 27,262,976 | 2,048 | 0 |
| `ew-extend` | neighbour IDs, per list | 9,000,000 | 36,000,000 | 4 | 0 |
| `d0016-filter-10` | neighbour IDs, per list | 655,360 | 10,485,760 | 16 | 0 |
| `a01` | neighbour IDs, per list | 775,540 | 10,036,500 | 12.9 | 249,520 |

Of the neighbour runs, 99.9 % start at the data row where the previous run ended (8,991,207 of
9,000,000 on `ew-extend`; 654,630 of 655,360 on `d0016-filter-10`; 774,560 of 775,540 on `a01`):
in CSR groups built by a bulk copy the lists of consecutive nodes have no gap between them.

Findings:

1. **Scattered survivors decode one tiny run at a time.** `a01`'s planner puts the amount threshold
   (54 % pass) before the 1 % time window, so stage 2 decodes `ts` at about half of all rows, as
   2.2 million runs of 2.2 values. Each run pays a segment lookup, a page pin, two divisions, the
   codec's bounds check and per-value path, and a null decode with its own pin: about 20 times
   the cost of decoding the value. The survivors are dense (gaps of a few rows).
2. **Neighbour IDs decode one list at a time.** `expand` decodes each served parent's list as one
   codec run. With 4 to 16 neighbours per node the per-run setup dominates the neighbour decode
   (25 % of `ew-extend`), although the lists are adjacent.
3. **Long runs are unpack-bound.** Where runs are long (`a02`, `d1024-filter-10`, stage 1 of
   `a01`) the cost is the codec's whole-chunk unpack and the frame-of-reference pass; native's
   unpack is SIMD C (`__fastunpack`). This is per-value work, not per-run setup.
4. **Validity writes for null-free columns** cost below 1 % once runs are long; the per-run null
   decode of finding 1 is the part that mattered (`writeValidity` 9.1 % on `a01`, all of it in
   `decodeNulls` of a column with a null chunk).
5. **Survivor compaction** (change 135.2 step 1) moves each fixed-width value with a bounds-checked
   `MemorySegment.copy` of a run-time width, 11 % of `a01` after step 1 below.
6. **Predicate order.** Owned predicates run in the order the filters were applied, not by
   selectivity. With the time window first, `a01`'s stage 2 would decode `amount` at 1 % of the
   rows. Ordering stages by estimated selectivity is planner work, not decode work (D5).

### D2. Native for comparison

Native's `PROFILE` of `a01` on temporal-medium (change 135 session) shows `SCAN_REL_TABLE`
emitting all 10,036,794 edges with their properties in 46 ms, and its `perf record` puts the
bit-unpacking (`__fastunpack*`, `IntegerBitpacking::decompressFromPage`) at about 4 % of the
query: native decodes each column of a node group's CSR region as long runs into its vectors and
evaluates the filter over the whole batch. Our equivalent of that work is finding 3; findings 1 and
2 are costs native does not have.

### D3. Steps

Each step is measured on AWS against the tree before it in one session and kept only with a win
beyond the noise rule (D4):

1. **Dense row spans** (finding 1). `Column.scan(long[] rows, ...)`, the CSR property decode at a
   batch's rows, extends each run of consecutive rows across gaps of at most 16 rows, up to 4,096
   rows. Such a span decodes once into decode scratch (two new `DecodeScratch` slots for values and
   validity), one segment and page run at a time through the codec's whole-chunk path, and the
   selected values and validity are gathered into the output with loops specialized for 8- and
   4-byte values. Pure runs keep decoding straight into the output. Only fixed-width bodies
   (integers, floats, 128-bit values) take spans; Booleans, internal IDs, strings and nested
   bodies keep their paths. The gap rows are counted as decoded values and scratch bytes and the
   gather as `DECODE` copies. A span writes its rows' validity in full, because an earlier run's
   null copy clears the bits after its range up to a word boundary (`Validity.copyInverted`); the
   differential test caught that.
2. **Adjacent lists** (finding 2). When every row of the group is emitted (no row versions, no
   enabled neighbour mask), `expand` extends the cursor's list over the following parents of the
   header window whose lists start where the previous one ends and fit the batch together, decodes
   their neighbour IDs as one run (`expandRun`, the per-edge fast path of change 135.1), and
   publishes each parent's prefix offset from its length. Duplicate parents never coalesce (a
   repeated list starts where its first copy starts). Lists separated by gaps, hidden rows and
   masks keep the per-list path.
3. **Compaction loops** (finding 5). `compactDecodedSlots` moves 8-, 4- and 16-byte values with
   typed loads and stores and moves validity in a separate pass; other widths keep
   `MemorySegment.copy`.

Candidates of the proposal not taken: a validity fill per window for null-free columns (finding 4:
below 1 %); one pin lookup per page run of a window and checks once per run (after steps 1 and 2
the remaining per-run work is a few percent; revisit if the gate shows otherwise); a faster
whole-chunk unpack (finding 3) is per-value codec work that every scan shares, a separate change if
wanted. Node scans keep their decode: their selected rows come from their own predicates
(`scanAt(int[])`), not from a CSR window.

### D4. Gate

AWS c7i, one worker, shallow idle, long warm-up; base = the change 135.2 tree, s1 = step 1, s12 =
steps 1 and 2, head = steps 1 to 3; interleaved in one session per cell. Cells: temporal-medium
a01-a03 and a06 with the controls of a01 and a02 (two forks), the fan-out count, sum and
`filter-10` cells, typed `extend` (types-medium), LDBC SF0.1 and SF1 (head against base). A step
is kept when its cells improve beyond 3 % on the medians and nothing regresses beyond the noise
seen in change 135.2's gate.

Results (AWS, 2026-11-18, three c7i.4xlarge hosts, one cell family per host so every comparison
stays on one host; jars built once on the laptop and shipped, SHA-256 recorded; medians of the
measured runs; checksums equal in every cell):

| Cell | s1 / base | s12 / base | head / base |
|---|---|---|---|
| temporal medium, 6 queries, round 1 (2 forks) / round 2 | 0.926 / 0.932 | 0.821 / 0.828 | 0.776 / 0.785 |
| temporal `a01` 1 % window (447 ms base) | 0.67 / 0.70 | 0.57 / 0.59 | 0.48 / 0.51 |
| temporal `a02` 10 % window (255 ms base) | 1.01 / 1.04 | 0.82 / 0.82 | 0.75 / 0.75 |
| temporal `a03` / `a06` | 0.90 / 0.97-0.99 | 0.86-0.87 / 0.94-0.95 | 0.85 / 0.91 |
| temporal medium, eager mode, 6 queries | - | - | 0.763 (`a01` 0.49) |
| typed `extend` (4 queries), round 1 / round 2 | 0.967 / 1.060 | 0.546 / 0.570 | 0.521 / 0.552 |
| fan-out (12 queries), round 1 / round 2 | 0.966 / 1.000 | 0.779 / 0.812 | 0.767 / 0.811 |
| fan-out degree 1 and 16 (`count`, `sum`, `filter-10`) | 0.94-1.09 | 0.51-0.78 | 0.46-0.80 |
| fan-out degree 256 and 1,024 | 0.92-1.09 (`d1024-count` round 1 0.58) | 0.95-1.01 | 0.94-0.98 |
| LDBC SF0.1 / SF1 (30 queries) | - | - | 0.965 / 1.002 |

LDBC's first run took one fork per variant in a fixed order; some short queries' minimums were
4-17 % higher on head (SF0.1 q01, q15, q25, q26; SF1 q11, q23, q26) and SF1 q17's median doubled
with equal minimums (6.03 against 6.28 ms, the bimodal q17 of change 135). An interleaved
re-check (two forks per variant, two rounds, order reversed in the second) gave median geomeans of 0.978 and 1.015 on SF0.1 and 0.962 and 1.026 on SF1, and geomeans of
the minimums of 0.984, 0.997, 1.003 and 0.999; the
slowest queries by minimum differ between runs, so the first run's minimums were session noise.

Step 1 is neutral where survivors are not dense (fan-out, typed: one predicate over long runs)
and takes `a01` to 0.67-0.70 and `a03` to 0.90; step 2 is the largest win wherever lists are short
(typed `extend` at four neighbours per node, fan-out degrees 1 and 16, every temporal query);
step 3 adds 3-15 % on the temporal windows and typed `extend`. All three steps are kept.

Against native (change 135.2's attribution session, same instance type, not the same session):
`a01` 214 ms against 262 ms, `a02` 191 ms against 308 ms, typed `ets-extend` about 460 ms against
734 ms.

### D5. Questions for the maintainer

1. **Predicate stage order** (finding 6). Ordering an extend's owned predicates by estimated
   selectivity (the time window before the amount threshold in `a01`) would cut stage 2's decode
   to 1 % of the rows. That is planner work; it would belong to a follow-up of change 135.2 or to
   change 135.3's scope review.
