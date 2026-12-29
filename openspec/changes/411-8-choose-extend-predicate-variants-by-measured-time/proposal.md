# Proposal: Choose extend predicate variants by measured time

Status: draft stub. Codegen block, part 8 of 11 (new, from the maintainer discussion of 2026-12-28:
"add fused extend kernels, maybe two or three variants, to the shadow execution"). Needs parts 6 and
7; part 3 for the row order. Each variant is an audit first; a variant whose bound is within noise
is closed with its numbers.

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
