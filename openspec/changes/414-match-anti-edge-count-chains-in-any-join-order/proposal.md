# Proposal: Match anti-edge count chains in any join order

Status: draft stub from the change 322 measurement (2026-12-28); scope to be designed.

## Why

LSQB q9 counts two `Person_knows_Person` hops, then a `Person_hasInterest_Tag` hop, with
`NOT (person1)-[:Person_knows_Person]->(person3)` and `id(person1) <> id(person3)`. With the
default rules the count rewrite turns it into one `COUNT_ANTI_EDGE_CHAIN` operator (about 0.1 s,
SF1, laptop). `CountChains.antiEdgeChain` copies native `tryRewriteAntiEdgeChainCount`, and like it
matches the join tree's shape, not the pattern: the mark join must sit under an inner join on one
node whose other side is the suffix chain. Under `DegreeMomentEstimates` the join order changes:
the mark join `HJ[person1, person3]` is on top of `HJ[person2]`, with the suffix hop inside the
prefix side. The rewrite declines ("no inner join on one node holds the mark join"), and q9 runs as
hash joins over 432,684,065 estimated rows: about 24 s at SF1 on the laptop, 235x on AWS (decision
"Degree-moment estimates stay opt-in"). Any rule that changes the join order risks the same loss.

## What Changes

- Match the rewrite on what the input computes, not on its tree shape. Inner hash joins on node
  IDs, extensions and node scans give the same rows in any join order, so collect the extensions
  (the edges), the one mark join (its key nodes and the negated extension over a node scan), the
  negating filter and the internal-ID inequalities, and check that the edges form the chain
  `n0 -[R]- n1 -[R]- n2` plus a suffix path from `n2`, with `R` the negated relationship between
  `n0` and `n2`. Every check the current matcher makes on tables, directions and stored
  directions stays.
- Default plans keep their shape and their rewrite; the change applies to every rule set. Native
  declines these shapes only because its join order never produces them under its own
  estimates; the counted rows are the same.
- Tests: the q9 shape under `DegreeMomentEstimates` is rewritten and counts the rows of the
  unrewritten plan; the existing declines (a property filter, a second mark, an extension outside
  the chain) still decline in every join order.
- Measure LSQB q9 under `moments` (laptop, then the AWS gate cells of 322).

## Capabilities

### Modified Capabilities
- `optimizer/rules` (count rewrites)

## Impact

`optimizer` (`CountChains`); no runtime change.
