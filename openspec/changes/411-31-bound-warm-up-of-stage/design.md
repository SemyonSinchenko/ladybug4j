# Design: Bound the warm-up of a stage

## Decisions

- **C2 thresholds by work.** The threshold time is taken when evaluations exceed 5,000
  (`Tier4InvocationThreshold`), or exceed 600 (`Tier4MinInvocationThreshold`) while evaluations plus
  evaluated rows exceed 15,000 (`Tier4CompileThreshold`), HotSpot's defaults on JDK 25. The 1,500
  evaluation floor stays. A stage method with several loops reaches C2 earlier, so the rule errs
  towards waiting.
- **Like with like.** The best time per row is kept per power-of-two class of a quantum's input rows
  (64 classes); a quantum is settled only against an earlier quantum of its class, so the first
  quantum of a class never counts as settled.
- **Bound.** Once the run, threshold and wall-time conditions hold, the class is warm after at most
  16 further quanta, settled or not. Being wrong costs at most the morsels the per-morsel choice needs
  to measure the class and leave it (411-30).
- **A failed quantum** adds its time to the key's warm-up time (the share bound) and nothing else.
- **No seed** from the warm-up: removed in 411-30 already (the first warm morsel runs generated).

## Tests

`StageDemandTest`, on the record with a test clock: full batches warm 75 quanta after the threshold;
one full batch then 16-row batches warm on the same schedule (cold forever before); a time per row
that rises every quantum is warm within the bound; a failed first quantum changes nothing but the
warm-up time (cold forever before); one-row batches wait for 5,000 evaluations.

Not added: the draft's query-level test (a parameter failing on the first row, then a good one).
Its timing depends on when the compile service publishes the class; the record-level test pins the
defect it would show.

## Gate and audit

Pending: the AWS run batched with 411-30 and 411-32 (per key: morsels and wall time from publication
to warm, which condition held last; keys never warm though their interpreted time passed ten
budgets; the deoptimization count of 411-1 repeated on this tree).
