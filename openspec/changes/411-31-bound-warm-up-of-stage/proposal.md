# Proposal: Bound the warm-up of a stage

Status: implemented in the working tree (2026-12-29); AWS audit and gate pending (batched with 411-30 and 411-32). Codegen block, from a review of change 411-6 (2026-12-29).

Depends on: 411-6 (archived). Before 411-32, which reuses the warm rule. Beside 411-13, which may
replace the signal; the bound is needed with any signal.

## Why

`StageDemand.Record.recordWarmUp` declares a class warm when it ran 1,500 evaluations, 150 ms passed
after the 600th, and the last quantum's time per row is within 1.15 of the best quantum. The best is
a minimum over every quantum since the class was defined, whatever its batch looked like, and nothing
bounds the wait. Until the class is warm no morsel runs generated.

Three inputs break it. The first two were reproduced by calling the real `StageDemand` class in a
harness with made-up batch times, not through a query:

1. **Small batches after a full one.** The fixed cost of a call is spread over fewer rows. With one
   2,048-row batch first and 16-row batches after (200 ns per call plus 1 ns per row), the class was
   still cold after 20,000 morsels. If about one batch in 100 is full, it settled after 220 morsels,
   against 80 for full batches only: luck decides.
2. **One failing batch.** `warmUp()` catches an evaluation error, counts the run, and records the full
   row count with the time until the failure. A failure on the first rows gives a time per row near
   zero, which no later quantum comes within 1.15 of. The record belongs to the stage key and outlives
   the failed statement, so one bad parameter value keeps every later statement of that key
   interpreted until the class is defined again. Also cold after 20,000 morsels.
3. **One-row batches (from HotSpot's flags, not measured).** 600 invocations start C2 only when
   invocations plus loop iterations exceed `Tier4CompileThreshold` (15,000); otherwise
   `Tier4InvocationThreshold` (5,000) applies. Batches of a few rows can pass 1,500 evaluations before
   C2 was ever requested, and count as warm on C1 code.

`warmNanosPerRow()` has the same defect in a milder form. It returns the last quantum and seeds the
generated average, so a small last batch can start the choice on the wrong path.

## What Changes

- **A bound.** Once the run and wall-time conditions hold, the class becomes warm after at most
  `WARM_SETTLE_QUANTA` further quanta (16 proposed), settled or not. Being wrong is cheap: the
  per-morsel choice measures the class on real morsels and leaves it if it is slow.
- **Like is compared with like.** The settled test compares a quantum only with the best quantum of
  the same power-of-two row-count class.
- **A failed quantum is not a sample.** An evaluation error ends the quantum; its time still counts
  against the warm-up share, but its runs and time per row are not recorded.
- **Work, not only calls, before C2.** The threshold is reached when the runs exceed 5,000, or exceed
  600 while runs plus evaluated rows exceed 15,000. The `WARM_RUNS` floor stays for batches with
  loops. The constants copy the HotSpot defaults; a stage method with several loops reaches them
  earlier, so the rule errs towards waiting.
- **No seed from the warm-up.** A class that becomes warm with no generated average runs its next
  morsel generated, as operator stages do, and the choice starts from measured morsels.
  `warmNanosPerRow()` goes away. Cost: at most one morsel per worker on a slower path.

## Audit first

Log, per key over the 411-10 suites, morsels and wall time from publication to warm, the rows of each
quantum, and which condition was last to hold. Count keys that never became warm although their
interpreted time exceeded ten budgets. If there are none, the bound and the failed-quantum fix still
land (they are correctness of the policy), and the row-count classes are dropped as unneeded.

## Requirement deltas

codegen/fused-stages, "Warm-up of a published stage" (modified): "the time per input row of the last
evaluations is within a fixed factor of the best seen" becomes "... of the best seen for batches of
similar size, or a bounded number of further quanta ran"; add "an evaluation that failed SHALL NOT
count as a warm-up sample".

- **Scenario: Shrinking batches.** WHEN a class is warmed on one full batch and then only on batches
  of 16 rows, THEN it becomes warm within the bound.
- **Scenario: A failed batch does not poison the key.** WHEN a statement fails during a warm-up
  evaluation and a later statement of the same key runs without error, THEN the class becomes warm as
  if the failed statement had not run.

## Tests

- `StageDemand.Record` directly, with a test clock: full batches, shrinking batches, a failure
  first, one-row batches. The second and third never become warm on the current code.
- Through a query: a parameter that fails on the first row, then a good one; the second statement's
  profile reports generated batches.

## Gate

AWS, the 411-10 cells, four forks: no cell worse beyond noise; the warm-up share stays within its
bound. Repeat 411-1's deoptimization count on this tree: its zero was measured before the warm-up
existed, and the warm-up repeats one batch up to 64 times.

## Capabilities

codegen/fused-stages (modified: "Warm-up of a published stage").
