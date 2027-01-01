# Proposal: Hoist segment checks out of decode loops

Status: draft stub, from the audit of 411-8 (2027-01-01); not implemented; unplaced.

## Why

The 411-8 audit (laptop container, JFR execution samples, 1 worker, temporal-medium, interpreted,
indicative) split the decode of relationship predicate columns by leaf method. In
a01_window_sum_1pct, `AbstractMemorySegmentImpl.checkBounds` held 0.14 and
`AbstractMemorySegmentImpl.isAlignedForElement` 0.07 of the predicate-column decode samples, against
0.17 for `Codecs$IntegerBitpacking.decodeValues` and 0.06 for the generated `BlockUnpack` itself;
in a08_window_case_score_filter 0.05 and 0.08. Predicate-column decode is 0.04-0.47 of the extend
in that audit, so these checks are a few percent of such queries. They suggest loops in
`Column`/`Codecs` that access `MemorySegment` with a per-element bounds and alignment check that C2
does not hoist: a non-final segment, a `long` index the loop does not prove in range, or an
unaligned layout on an aligned access path (AGENTS.md: validate once per batch, then loop raw).

## What Changes (candidate)

1. Find the loops behind the samples (JFR line numbers, or `-XX:+PrintCompilation`/perfasm on
   host C) in `Codecs$IntegerBitpacking.decodeValues`, `finishInPlace`, `Column.gatherSpanValues`,
   `Column.copyRanges` and `Validity.copyInverted`.
2. Reshape them to counted `int` loops over final local segments with one range check before the
   loop, or use unaligned layouts where the buffer is not proven aligned.
3. Measure on AWS: temporal-medium and types scans, interpreted and adaptive, 1 worker, against
   the tree before.

## Capabilities

None expected (no behaviour change).
