# Proposal

Draft stub from change 037 (2026-12-17), carrying the items of the 009 draft that 037 did not take; the
maintainer places it in the order table.

Depends on: 037-fuse-filter-then-lazy-decode.

## Why

037 generates one kernel per node-scan predicate stage, keeping the stage structure: each stage reads its
decoded slots and refines the selection, and the projected columns are decoded at the survivors afterwards. Base
against 037's kernels (AWS host C, c7i, scenario `medium`, three interleaved rounds, medians) gave a geomean of
0.89 at 1 worker and 0.85 at 8 in eager mode; `node-bool` keeps `copyRanges`, `copyRun` and `RowOutput.add` (about
45 % in 009's profile) and string decode (038). Not taken from the 009 list:

- one generated stage over all decoded predicate columns instead of one per conjunct;
- decoded runs as fused-stage input shared by every stage;
- generated selection output kept in its produced form;
- the interpreter's AND over 64-lane words;
- dense speculative evaluation of fallible nodes (legacy 135.15 D2.1);
- a flat single value without a domain-wide offsets window (legacy 132.1);
- per-scan `Column`/`Pairing`/dictionary objects moved to reusable state (legacy 130.1);
- loop-shape rules checked by a JIT-log test (`checkBounds` 5-12 % of scans in the 005 session).

## What Changes

To be designed from a fresh attribution of the 037 tree; each mechanism carries its own gate and, for vector or
multi-flavor kernels, a kernel decision record.

## Impact

`storage` scan states, `processor` scan operators, `codegen` fused stages and kernel emitter.
