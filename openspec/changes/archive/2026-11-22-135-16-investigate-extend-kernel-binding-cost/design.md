# Design

## D1. The kernel restored

Change 135.2's step 3 was never committed; a saved patch of it was adapted to the current tree.
`ScanPredicateKernel` (processor) and `GeneratedScanPredicate` (codegen): each predicate stage an
extend owns is lowered by the kernel emitter to one fused stage, bound per worker in eager, tiered
and adaptive modes; interpreted mode is unchanged; a stage the emitter cannot generate keeps its
interpreted evaluator. A JFR event `ladybug4j.ScanPredicateWindows` reports calls, rows and a
window-size histogram per stage (one null check per window when off).

Decoded window sizes (temporal small and typed small, deterministic): the first stage of a01/a02,
fan-out `filter-10` and typed extends see full windows (1,941-2,048 rows per call); a01's second stage
765 and its third stage about 20 rows per call.

## D2. Raising predicates in extends

An extend now takes conjuncts that may raise (`DECIMAL` and integer arithmetic, division, `CASE`
scores) under change 135.15's placement rule (its design D2.3): such a conjunct is owned only when
every earlier conjunct of its filter chain is owned, and it runs after them on the rows they kept.
Differential tests (`ExtendPredicateKernelTest`) cover false or null guards in front of failing
conjuncts, overflow, division by zero and decimal cast failures at kept and dropped rows, `CASE`
scores including a raising branch, and a guard the extend cannot own; all modes report the same
message, node and row. The main-spec scenario "A filter that may raise stays" no longer holds; the
requirement is replaced (delta). New temporal cells: a07 (exact `DECIMAL` fee), a08 (`CASE` score in
`WHERE`), each with a control; new typed cells `ed1`-`ed8-extend` (predicate depth 1, 2, 4, 8, about
10 % kept).

## D3. First gate and attribution

AWS c7i.4xlarge, one worker pinned, C1E/C6 disabled, interpreted and eager in one runner
invocation per cell, two forks, native in the same session. Eager / interpreted:

| Cells | Geo | Notable |
|---|---|---|
| temporal medium (16) | 0.87 | a01 1.094, a02 1.241, a06 0.642, a08 0.831 |
| typed extend (8) | 0.90 | ed1 0.854, ed4 0.756, ed8 0.750 |
| fan-out (24) | 1.03 | d0004-filter-10 1.769, d0016-filter-10 1.209 |

Attribution (async-profiler CPU over the measured window, PrintInlining, JMH perfasm) of a01, a02
and `ets-extend`: frame binding is 0.13-0.26 us per window, at most 1.7 % of the extend; the stage
call costs at most 0.035 us per window; shared kernels are inlined into the stage. Change 135.2 D5's
"the frame binding per window costs the rest" does not hold. The whole regression was evaluation:
the generated filter loop was scalar, loaded validity one byte per row and branched on every
comparison, so its cost grew with the pass rate (1.1 ns per row at 2.5 % kept, 4.5 ns at about 45 %)
while the build-time kernel stayed flat; the JMH ladder kept 10 % of rows and never showed it.
a06's gain comes from other generated regions; a08's from the extend's `CASE` stage.

## D4. Cuts (task 2.1)

1. The emitter's filter step, shared by every generated filter region, builds each 64-row result
   word without a branch for null-propagating, error-free comparisons and arithmetic, then ANDs it
   once with the validity words. It also fixes a defect: a later run over the same rows could
   evaluate rows an earlier filter had dropped. Locally, depth 1: 0.41 / 0.63 / 0.67 of before at
   10 / 50 / 90 % pass.
2. The interpreted extend predicate path copies kept positions once in bulk instead of per row
   (0.46-0.92 of before).
3. The per-window mask initialization uses the all-selected flag (0.96-0.97 at 16-row windows).
4. `ExtendPredicateBenchmark` gained a pass-rate parameter (10, 50, 90 %).

## D5. Re-gate

Same rules. Eager / interpreted: temporal medium 0.822 (a01 and a02 no longer slower; a06 0.611,
a06_ctl 0.443, a08_ctl 0.666), typed extend 0.914, fan-out 0.986 (`d0016-filter-10` 1.24 from one
slow fork, 34.9 against 16.4 ms). LDBC SF0.1 and SF1 against the tree before this change, run twice
on the same host: change / before 0.99-1.05 by mode and scale. The cells above 1.15 (for example
q11 SF0.1 interpreted 2.34, q03 SF1 eager 3.4, q12 SF1 interpreted 1.94) are the two-state fork effect
of changes 135.6-135.6.2: each flips between a fast and a slow steady state, the slow state appears
in the earlier tree's forks too (q11: 2.4 against 5.5 ms in both), slow-fork rates match (21 % against
20 %), and these queries own no extend predicate, so no kernel is bound. Over forks in the fast state,
change / before is 0.98-1.03. Interleaved locally: q11 0.935, q03 1.01-1.03.

## D6. Outcome by the gate rule

The kernel wins beyond the noise rule on depth-4 and deeper predicates (`ed4`, `ed8` 0.75) and on
`CASE` score predicates (a08), with no regression beyond the noise rule elsewhere: **kept**, with the
cuts of D4, for every owned predicate stage. The generated-evaluation requirement is added (delta).
Recommended for the next LDBC control: at least four forks per cell, or comparison by fork state.

Open for the maintainer (change 135.25): whether change 145.1 keeps generated kernels as a
non-goal. The measured reason for that non-goal (change 135.2 D5) no longer holds.

The local `check` passes except `checkDatasetManifest` (the LSQB pins, as at HEAD).
