# Proposal: Enumerate join orders independently of pattern order

Status: draft stub, from the phrasing probe of draft 500 (2026-12-31). Not implemented; unplaced.

## Why

Writing the comma-separated patterns of one `MATCH` in another order, or a linear chain from its
other end, changes the plan: 10 of 18 comma reorders (LDBC q01, q18, q19, q22, q24, q26, q27,
q28, q30; LSQB q2) and 3 of 39 chain reversals (shapes bi06, ic01, ic12). LSQB q2 at SF1 goes
from 0.63 s to 14.4 s (22.9x, one laptop process): the reordered text loses the intersection
plan and runs binary hash joins with accumulations; LDBC q22 4.2x at SF0.1. In the reordered q2
the labels of `person1`/`person2` sit on their second mention, which may matter as well.

## What Changes (candidate)

Find what the order feeds: query-graph node and edge numbering, the enumerator's first node,
tie breaks between equal costs, the retention of candidates (`CanonicalRetention`), label
binding on a later mention, and intersect candidacy. Make each a function of the query graph,
not of its text order (canonical numbering, or ties broken by a canonical key). Every
permutation of q2's patterns, and both directions of every corpus chain, must fingerprint alike.
