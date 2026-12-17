# Proposal

Depends on: 009-fuse-decode-word-at-a-time (archived); 016 for opt-in switches of any mechanism that loses its gate.

Status: draft stub from change 009 (2026-12-15); the maintainer places it in the order table.

## Why

Change 009 made scan decode cheaper (validity words, sparse UTF-8 commit, ALP exceptions by typed access, node-scan
compaction of decoded predicate slots, block-aligned dense spans, bit-unpack staged through heap words) but kept the
stage structure: one stage per conjunct, interpreted for node scans, generated only for an extend's owned conjuncts,
and filters above a scan do not narrow what it decodes. Its profiles (plan `attribution-009c`, AWS c7i.4xlarge,
scenario `medium`, 1 worker, async-profiler) leave:

- `node-double` dominated by the arithmetic kernels after the decode fixes (5.7x -> about 1.5x native in the 009
  smoke): the vector arithmetic flavors (nullable INT64 and DOUBLE `+` first; 135.22 JMH: vector nullable INT64 `+`
  0.44 of the interpreter) were not built.
- `node-bool`: `copyRanges` 17.9 %, `copyRun` 16 % and `RowOutput.add` 11.6 % after 009's short-run copies; the rest
  belongs to the string layout (038).
- The dense span gap is one constant (64 rows); at 1 % selectivity gap 16 was about 8 % faster (009 design D8, plan
  `tune-009-span-gap`, tuning smoke). A gap chosen from the codec's bit width and the batch density is open.
  009's recheck (`gate-009-hub-recheck`, c7i, 4 rounds) left the 1 % hub filter at depths 1 and 4 at 1.07-1.08 of
  the 008 tree, the size of that gap effect; the gate for this item is those two queries back within noise of the
  008 tree without losing the 10 % filter's 0.68-0.74.
- Items of the 009 proposal not taken: fused filter then lazy decode (one generated stage over all decoded
  predicate columns, then the projected columns at the survivors); decoded runs as fused-stage input shared by
  every stage; generated selection output kept in its produced form; the interpreter's AND over 64-lane words;
  dense speculative evaluation of fallible nodes (135.15 D2.1); a flat single value without a domain-wide offsets
  window (132.1); per-scan `Column`/`Pairing`/dictionary objects moved to reusable state (130.1); loop-shape rules
  checked by a JIT-log test (`checkBounds` 5-12 % of scans in the 005 session).

## What Changes

- To be designed from a fresh attribution of the 009 tree; each mechanism carries its own gate and, for vector or
  multi-flavor kernels, a kernel decision record.

## Impact

`storage` scan states and `Column`, `processor` scan and extend operators, `codegen` fused stages and kernel emitter.
