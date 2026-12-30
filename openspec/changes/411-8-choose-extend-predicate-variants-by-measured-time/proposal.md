# Proposal: Choose extend predicate variants by measured time

Status: draft stub, kept by the maintainer (2026-12-29): its open questions (E2, E3) are worth checking. Codegen block, part 8 of 11 (new, from the maintainer discussion of 2026-12-28:
"add fused extend kernels, maybe two or three variants, to the shadow execution"). Needs parts 6 and
7; part 3 for the row order. Each variant is an audit first; a variant whose bound is within noise
is closed with its numbers.

**Audit note (2026-12-29, laptop, not a gate):** the E1 losses in the table above no longer
reproduce on the working tree. Fan-out `filter-10` queries, 1 worker on CPUs 2,3, one fork, 10+
runs after a 5-10 s warm-up, median ms, interpreted (E0) vs eager (E1):

| Degree | 1 | 4 | 16 | 64 | 256 | 1,024 |
|---|---|---|---|---|---|---|
| E0 | 28.3 | 18.3 | 12.6 | 9.4 | 8.3 | 7.0 |
| E1 | 26.0 | 15.6 | 10.2 | 7.0 | 6.0 | 5.2 |
| E1 / E0 | 0.92 | 0.85 | 0.81 | 0.74 | 0.72 | 0.74 |

So a per-window E0/E1 choice has nothing to win on this grid; the AWS confirmation (four forks)
is pending. If it holds, the E0/E1 selector is dropped and the part reduces to E2 and E3, each
audit first.

AWS (gate v3 of 411-10, c7i.4xlarge, C1E/C6 off, 1 worker on CPUs 2,3, one fork per query per
round, rounds 1-2 of 4, eager round 1 only; ratio of medians; all four rounds: adaptive / E0 0.874, E1 / E0 0.877, per-round 0.860-0.888, no query above 1.05), E1 (eager) and the adaptive default against E0
(interpreted):

| Degree | 1 | 4 | 16 | 64 | 256 | 1,024 |
|---|---|---|---|---|---|---|
| E1 / E0, filter-10 | 0.90 | 0.82 | 0.78 | 0.71 | 0.69 | 0.82 |
| adaptive / E0, filter-10 | 0.89 | 0.82 | 0.77 | 0.71 | 0.68 | 0.69 |

Over all 24 fan-out queries (count, filter-10, sum, two-hop) E1 / E0 is 0.901 and adaptive / E0
0.874. The only E1 losses above 5% are d1024-sum (1.09) and d1024-two-hop (1.03); adaptive does not
lose there (0.93, 1.01). The E1 losses of the table above are confirmed gone. The per-window E0/E1
selector is dropped from this part. Re-open if a later round or host disagrees.

**Session A (AWS c7i host C, 2026-12-30, fan-out `filter-10`, 1 worker, 4 forks), eager over
interpreted:** d0001 0.90, d0004 0.81, d0016 0.75, d0064 0.71, d0256 0.67, d1024 0.69. E1 wins at
every degree on a second host; the E0/E1 selector stays dropped and the part is E2 and E3 only.

## Why

Generated extend kernels give large wins on some shapes and lose on others:

| Variant | State | Wins | Loses |
|---|---|---|---|
| Generated predicate kernel over decoded columns (135.16) | kept, eager and adaptive | windows and CASE scores: a06 0.61, typed extend ed4/ed8 0.75, temporal medium 0.82 | low-degree fan-out with high pass rate: d0004-filter-10 1.77, d0016-filter-10 1.21; a01 1.09, a02 1.24 |
| Fused decode L1, compare in place (135.21) | rejected | nothing beyond noise | — |
| Fused decode L2, unpack and compare (135.21) | rejected | — | up to 2.05 (d1024-filter-10), ed8 1.33 |

The L2 rejection was no fair test: it unpacked one value at a time and repeated the unpack for every
predicate stage. Profiles later found predicate decode at 38-58 % of extend time on window and CASE
AML shapes, integer bit-packing at 57-74 % of that, uncompressed 20-37 % (151.5, status "revisit:
rebuild L2 with word-at-a-time whole-run unpack shared across stages"; never drafted). Which variant
wins depends on degree (window length), pass rate and codec, so no static choice fits.

## Variants

- **E0, interpreted:** decode the predicate columns (whole-run unpack into scratch, dense row spans,
  survivor compaction), then the build-time kernels.
- **E1, generated predicate kernel:** today's 135.16 stage over decoded columns (branch-free 64-row
  filter word, validity once).
- **E2, fused decode and compare:** word-at-a-time unpack of bit-packed integer runs compared
  without writing the predicate column, the unpack shared across the stages that read one column.
  Only for bit-packed integer predicate columns (L1 showed no gain on uncompressed bytes).
- **E3, fused extend and filter:** test each neighbour while walking its CSR list, so neighbours that
  fail never enter a window; aimed at sparse, selective extends. Unmeasured: its audit first bounds
  the share of extend time spent writing windows whose rows a predicate then drops. Closed if that
  share is within noise.

## Choice

- **Exact facts first:** the codec, per chunk (E2 only over bit-packed integers); the window length,
  per batch. The fan-out losses are small windows, so the audit first checks whether a fixed window
  threshold for E1 (a batch-fact rule, no measurement) removes them. Conjuncts that may raise keep
  their deferred first-error order, which E2 and E3 must reproduce or not apply.
- **Measured facts for the rest:** pass rate and time per row per variant, through part 7's selector,
  with exploration on shadow batches.
- **Cheap shadows:** an extend's output is a function of its input node IDs and the snapshot, so the
  shadow copies only the sampled batch's bound node IDs (at most 2,048 longs, 16 KB, a counted copy
  into a pooled buffer), re-runs the extend with the variant through its own page pins, discards the
  output and compares its selection with the foreground's. It retains no foreground buffer.
- **Row order:** E3 may emit neighbours in another order than E0; part 3 makes that allowed.

## Audit first

- Fan-out grid (degree 1-1,024 x pass rate 0.1-99 %), temporal medium and large, typed extend depth
  ladder ed1-ed8, AML cells a01-a15: time E0 and E1 (and prototypes of E2 and E3) with forced
  variants; record where each wins and whether a window-length threshold separates E0 from E1.
- Profile split for E2: decode, compare, compaction; for E3: window write share.

## Gate

Geomean at most 0.95 on the extend-heavy cells, no cell above 1.03 against the best fixed variant per
cell plus noise, LDBC/LSQB controls within noise, identical results and error outcomes; AWS c7i,
1 and 8 workers, at least four forks, HEAD-vs-HEAD noise cell.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("Generated evaluation of owned extend predicates": variants)
- `processor/relational-operators` (extend variants, profile)
- `storage/provider-contract` (word-at-a-time unpack for E2, if it survives)

## Impact

`codegen`, `processor` (extend), `storage` (bit-unpack runs); decision records for any new Vector API
use in `docs/not-for-humans/kernel-decisions.md`.
