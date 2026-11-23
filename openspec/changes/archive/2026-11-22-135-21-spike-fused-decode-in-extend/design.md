# Design

A spike. Its prototypes were measured and then removed; the AML-shaped benchmark cells (task 1.4)
stay in the temporal workload. The decision belongs to change 135.25.

## D1. Prototypes measured

- Contract: `common.vector.DecodedRuns` (the decoded runs of one window, as call arguments) and
  `DecodedRunKernel` (writes kept positions into the mask), filled by storage's relationship scan
  state; generated code named only a `common.vector` per-value unpack helper and held no storage
  state, so no module edge was added.
- L1: each span decoded once into scratch, every owned predicate stage run over it with one call per
  stage, predicate-only columns never written to the scan chunk.
- L2: bit-packed, constant and uncompressed 8-byte pages read directly by the predicate (values
  compared as they are unpacked); ALP was not fused. Codecs in use: temporal `ts`/`amount`
  bit-packed; typed `w`/`ts` bit-packed, `x` ALP and uncompressed; fan-out weight constant and
  bit-packed.
- Both behind a system property, default off; differential tests per codec, nulls, tails, run
  boundaries and the raising-predicate guard order of change 135.16.

## D2. Measurement

AWS c7i.4xlarge, 2026-11-22, one worker pinned, C1E/C6 disabled, two forks per run, levels in the
order off, L1, L2, L2, L1, off (temporal large: one run per level, its runs took about two hours
each); off ran interpreted and eager in one invocation, L1 and L2 eager; checksums equal in every
cell. Ratios against eager without fusion (the change 135.16 kernel):

| Cells | L1 / eager | L2 / eager | Eager / interpreted |
|---|---|---|---|
| temporal medium (17, incl. AML a09/a10) | 1.005 | 1.077 | 0.792 |
| temporal large (17, one run per level) | 0.983 | 1.008 | 0.817 |
| typed extend (8, incl. depth ladder) | 1.035 | 1.143 | 0.907 |
| fan-out `filter-10` (6) | 1.075 | 1.294 | 0.951 |

L1 is neutral on temporal (best single cells on large: a01 0.89, a07 0.87, one run) and slower on
typed extend and fan-out; L2 is slower everywhere it differs, up to 2.05 on `d1024-filter-10` and
1.33 on `ed8-extend`: it unpacks one value at a time and repeats the unpack when a column is read by
two stages. The `FusedDecodeBenchmark` JMH smoke run under perfasm was inconclusive (errors larger
than the scores). Notable for change 135.25 but not from this spike: the AML `CASE` score cell
`a10_aml_case_score` runs at 0.285 of interpreted with the change 135.16 kernel.

## D3. Recommendation (for change 135.25)

Neither level wins beyond the noise rule; decode fusion into extend predicates is not worth a
follow-up now. If revisited, L1 is the only candidate (it removes the predicate-only column copy),
with word-at-a-time unpack of whole runs and one unpack per column shared by all stages, measured on
temporal large with at least two runs per level.
