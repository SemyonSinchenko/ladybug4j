# Proposal: Rank in-scan predicates by cost

Status: draft stub. Codegen block, part 4 of 11 (split out of the former draft 413, item 5). Needs
no other part; deterministic and plan-time.

## Why

Scan and extend predicate stages (`ScanPredicates`; storage/provider-contract "Scan predicate pass
estimates") run fixed-width predicates first, then by ascending estimated pass fraction. The order
ignores each stage's cost, although the first stage to read a column also pays for its decode, and
decode is a large share of scan and extend time (151.5: predicate decode 38-58 % of extend time on
window shapes; integer bit-packing 57-74 % of it).

## What Changes

- Rank by `c / (1 - p)` instead of `p` alone, where `p` is the estimated pass fraction and `c` the
  stage's cost per input row, including the decode of the columns no earlier stage decoded. A shared
  column makes the costs depend on the order, so a greedy pass recomputes `c` after every pick.
- Start with fixed per-encoding decode costs from `measurements.md`, as a deterministic plan-time
  order. A measured cost per stage is a later step (part 7's selector).
- Kept: the range-group adjacency, and the rule that a conjunct that may raise runs after all
  candidates before it. "Fixed-width first" becomes a consequence of the cost instead of a class of
  its own, unless the audit shows it is needed.

## Audit first

For node scans and extends with two or more predicate stages in the LDBC, LSQB, FinBench, SNB and
scenario/types corpora, count those whose order the rank changes, and time both orders. Close the
change if no changed order beats today's beyond noise.

## Gate

Geomean at most 0.98 on the queries whose order changes, no query above 1.03, identical results
including error outcomes; HEAD-vs-HEAD noise cell, at least four forks.

## Capabilities

### Modified Capabilities
- `storage/provider-contract` ("Scan predicate pass estimates": the order's rank includes cost)

## Impact

`storage` (`ScanPredicates`), `processor` (extend predicate stages).
