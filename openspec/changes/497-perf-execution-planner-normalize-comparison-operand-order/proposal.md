# Proposal: Normalize comparison operand order

Status: draft stub, from the phrasing probe of draft 495 (2026-12-31). Not implemented; unplaced.

## Why

`x.p = lit` and `lit = x.p` mean the same, but 7 of 26 corpus queries plan differently when the
first equality is written literal first (LDBC q01, q07, q09, q17,
q23, q24, q27; scratch probe at SF0.1, at most 2.5x on a one-millisecond query). q07 keeps the tag's index seek but swaps its join sides, which
points at a selectivity or pushdown rule that only recognizes property-first comparisons.

## What Changes (candidate)

Find where operand order matters (filter selectivity, predicate pushdown into scans, index seek
detection, seed sampling) and normalize comparisons with one constant side to property-first
(flipping `<`/`>`), once, before planning. Plans of both spellings must fingerprint alike
(draft 495's test).
