# Design

## Context

`StringKernelPolicy` (function/string) decides per morsel between the scalar and the Vector API
paths of the ASCII `EQUALS` and `CONTAINS` kernels. It is bound by the `function/byte-strings`
requirements "SIMD enablement policy" (a vector row only where the measured median improvement
meets the recorded margin, every row traced to a measurement) and "Selection and validity
integration" (contiguous and bitmap selections may take the vector path, ordered indexed selections
dispatch scalar). There is no kernel decision record for the string kernels in
`docs/not-for-humans/kernel-decisions.md`; the policy's evidence was the stage 15 smoke table.

The matrix has 3 haystack buckets (`h0` 0-15 bytes, `h1` 16-63, `h2` 64+, the morsel's mean value
length), 3 needle buckets (`n0` empty, `n1` 1-15, `n2` 16+), the selection forms `ALL` and
`BITMASK`, and 2 null buckets (`null0` none, `null1` 1-100 %), per operation: 72 rows. The stage 15
smoke run measured 8 of them (`ALL`, no nulls); all 72 chose scalar. Its comment says the vector
kernels allocate per row through masked tail loads, which `AsciiVectorKernels` no longer uses
(full-vector loads only, scalar word tails).

## D1. Measurement

- **Benchmark:** `StringKernelBenchmark` extended to the grid this change needs:
  - shapes at each bucket's edges and inside it: `EQUALS` 8, 15, 16, 20, 32, 40, 63, 64, 100, 128
    (needle of the same length); `CONTAINS` haystack:needle 8:3, 15:3, 15:8, 16:3, 32:3, 32:12,
    63:3, 32:20, 63:20, 64:3, 128:3, 128:12, 64:20, 128:20, 128:40;
  - `form` `ALL`, `BITMASK` and `INDEXED`, the latter two selecting a seeded random half of the
    rows;
  - `nullPercent` 0 and 10;
  - setup checks that each context ran its own path, so a policy rule cannot silently send the
    "vector" context to the scalar loop.
- **Indexed selections:** the policy sent every `INDEXED` morsel to scalar before consulting the
  matrix ("indexed selection requires scalar row order"). The vector loops walk the same selection
  cursor in row order as the scalar loops and vectorize inside one value, so the rule has no
  correctness reason. It becomes matrix rows (the same buckets over a third selection form), which
  the measurement decides like the others.
- **Run:** the change 135.10 kit (`rebaseline.py`, phase `string-kernels`, now the `grid` JMH preset:
  2 forks, 3 x 1 s warm-up, 5 x 1 s measurement, GC profiler) on three AWS `c7i.4xlarge` hosts,
  each pinned to one CPU, the shapes split by `STRING_GRID_SHAPES` (A `EQUALS`, B and C `CONTAINS`).
  Vector and scalar of one cell always run on the same host.
- **Improvement** = (scalar - vector) / scalar, as at stage 15; a bucket's value is the median over
  its measured lengths.

## D2. Decision rule

A row chooses the vector path when all of these hold:
- its median improvement meets `MINIMUM_MARGIN_PERCENT` (10 %);
- no measured length of the bucket loses by more than the margin (a bucket is not enabled on the
  strength of its long values when its short values lose);
- the vector path allocates no more per operation than the scalar path (both carry the same
  per-morsel constant; any per-row allocation would show as hundreds of bytes per 2,048-row
  operation) and the allocation-budget test passes on the vector loops.

Rows the grid does not reach stay scalar and unmeasured with the reason: `EQUALS` rows whose needle
bucket differs from the haystack bucket (values of the needle's length are a minority of such a
morsel, and unequal lengths return before any byte is read), `CONTAINS` rows with an empty needle
(no bytes read) or with `h0-n2` (the needle is longer than the mean value).

## D3. Measured machine

The AWS hosts' preferred byte species is 512 bits (`UseAVX=3`, `MaxVectorSize=64`, checked on host
A with JDK 25.0.4.1), while `StringKernelPolicy.BASELINE` named the stage 08 laptop
(`x86_64-linux`, JDK 25, 256 bits). The policy compares the current machine with `BASELINE` before
reading the matrix, so on the gate machine every morsel already went scalar with "current machine
does not match measured machine", whatever the matrix said. The grid ran on the 512-bit species,
so `BASELINE` becomes `x86_64-linux`, JDK 25, 512 bits: the new rows apply where they were
measured, and a 256-bit machine (the maintainer's laptop) dispatches scalar until it is measured,
consistent with the kernel decision rule that laptop numbers never decide.
`WARMUP_ITERATIONS`/`SAMPLE_ITERATIONS` now state the grid preset (3 warm-up, 2 forks x 5).

## Results

AWS `c7i.4xlarge` x 3 (Intel Xeon Platinum 8488C, shallow idle states only, the benchmark pinned to
CPU 1 of each host), Temurin 25.0.4.1+1, JMH 1.37 `grid` preset (`-f 2 -wi 3 -w 1s -i 5 -r 1s -prof
gc`), 2026-11-19 21:51-22:27Z; tree = `HEAD` 573f116b plus this change's benchmark. 300 cells
(25 shapes x 3 forms x 2 null shares x 2 paths); data in the session results, not committed.

Median improvement over the bucket's lengths, worst length in parentheses, percent:

| Bucket | lengths | ALL null0 | ALL null1 | BITMASK null0 | BITMASK null1 | INDEXED null0 | INDEXED null1 | Decision |
|---|---|---|---|---|---|---|---|---|
| `equals-h0-n1` | 8, 15 | +13 (-9) | +17 (+1) | +27 (+10) | +22 (+5) | +26 (+11) | +22 (+6) | vector |
| `equals-h1-n2` | 16, 20, 32, 40, 63 | +32 (+17) | +35 (+7) | +46 (+17) | +28 (+9) | +41 (-2) | +37 (+10) | vector |
| `equals-h2-n2` | 64, 100, 128 | +44 (+19) | +26 (+12) | +42 (+14) | +30 (+25) | +31 (+19) | +29 (+22) | vector |
| `contains-h0-n1` | 8:3, 15:3, 15:8 | -5 (-49) | -6 (-22) | -11 (-40) | -11 (-18) | -12 (-47) | -10 (-21) | scalar |
| `contains-h1-n1` | 16:3, 32:3, 32:12, 63:3 | +26 (-1) | +26 (+2) | +13 (-3) | +11 (+3) | +17 (-5) | +13 (-1) | vector |
| `contains-h1-n2` | 32:20, 63:20 | +32 (+14) | +31 (+13) | +26 (+7) | +24 (+6) | +25 (+7) | +24 (+6) | vector |
| `contains-h2-n1` | 64:3, 128:3, 128:12 | +77 (+77) | +77 (+74) | +75 (+68) | +73 (+63) | +76 (+74) | +73 (+67) | vector |
| `contains-h2-n2` | 64:20, 128:20, 128:40 | +69 (+69) | +68 (+67) | +74 (+60) | +71 (+57) | +73 (+64) | +71 (+56) | vector |

- **Allocation:** scalar 32.1-33.8 B/op and vector 32.0-32.7 B/op in every cell: the per-morsel
  constant, no per-row allocation. The new allocation-budget test
  (`warmedVectorProjectionAndFilterStayWithinTheMorselConstant`) confirms it on the vector loops for
  both operations and all three selection forms.
- **Decision (D2):** 42 of the 48 measured rows choose the vector path; `contains-h0-n1` stays
  scalar on every form (the vector path is 5-12 % slower at the median and up to 49 % at 8 bytes).
  `equals-h0-n1` `ALL` without nulls is enabled with its 15-byte length 8.9 % slower, inside the
  margin; the 8-byte length is 35 % faster. 24 rows stay unmeasured with their reason (D2).
- **What wins below 64 bytes:** with 64 lanes, a value shorter than 64 bytes takes no vector load;
  the vector path's `EQUALS` then compares 8-byte words, and its `CONTAINS` scans candidates byte by
  byte and verifies them in words. Its gain there over the scalar kernels (byte loops) is the word
  compare, not SIMD. The scalar kernels stay byte loops: they are the reference path, and string
  predicates are 0-1.9 % of the LDBC queries (change 132), so no follow-up change is proposed.
- **Indexed selections:** they behave like `BITMASK` (both visit half of the rows through the
  selection cursor); every indexed row follows the matrix now.
- **End to end:** not measured; no checkpoint query's time is dominated by these kernels.
