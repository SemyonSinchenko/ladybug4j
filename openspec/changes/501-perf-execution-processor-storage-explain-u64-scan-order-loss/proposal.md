# Proposal: Explain the u64-expr loss of the measured scan predicate order

Status: draft stub, from the gate of 411-9 (2026-12-31; numbered 492 until the merge of 2027-01-01 that brought main's 492); not implemented; unplaced.

## Why

411-9 orders a scan's predicates by measured time (`ScanPredicateOrder`, `ScanPredicateFilter`).
Its gate (g9: AWS c7i.4xlarge host C, C1E/C6 off, 4 rounds, warm windows 10-12 s warm-up and
3-4 s measure, base = `f8709fc5`) measured types-medium `u64-expr` at 1.019 (adaptive, 1 worker),
1.017 (interpreted, 1 worker) and 1.045 (adaptive, 8 workers) against the base, with head/twin
1.000. The query never switched order in any version (switch log on the laptop, types-small), so
the loss is not a worse order. Candidates: the per-batch bookkeeping of a two-stage scan (row
counts on every batch, timing on every 16th), or a JIT inlining effect of the added `stageAt` and
`startEvaluation` calls in the scan loops. The gate measured the first version of 411-9; the
archived version (decode time per column, fastest timed call per flush window) was checked on the
laptop only and was not gated on AWS.

## What Changes (candidate)

1. Re-measure `u64-expr` (and `i64-expr`, `i8-expr` as neighbours) against the base on AWS, with a
   twin, to see whether the loss survives in the archived version.
2. If it does, attribute it: JFR or a JMH case of the scan with 411-9's bookkeeping disabled, and
   the inlining log of `ChunkedNodeGroup.decodeFiltered` and `ScanPredicateFilter` with and
   without the change.
3. Narrow the bookkeeping (for example stop counting once the order has been stable for a window)
   or restore the inlining, with an allocation-budget test unchanged.

## Capabilities

`storage/provider-contract` ("Measured order of scan predicates"), only if the fix changes the
measurement rule.
