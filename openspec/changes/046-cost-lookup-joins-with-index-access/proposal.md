# Proposal

Draft stub from change 013-2 (2026-12-16); the maintainer places it in the order table.

Depends on: 013-2-revisit-join-order-and-join-methods (design D5).

## Why

Candidates C21 (lookup-join limits) and C27 (cost-based secondary index use) of 013-2 come together. 013-2 measured
a lookup join over a filtered inner as a blanket rule, and it lost (design D5). Scope: host A (c7i), LDBC SF1, warm
JVM in jshell, 2 rounds of 25 runs, medians in ms, prototype/base:

- q04: 0.53x at t1, 0.89x at t8.
- q29: 0.84x at t1, 0.59x at t8.
- q06: 1.00x at t1, 0.70x at t8.
- q01: 1.84x at t1, 2.37x at t8.
- q12: 1.12x at t1, 1.51x at t8.
- s-ic03: 0.87x at t1, 1.20x at t8.

The prototype was not a fair test. Enumeration prices the hash-join alternative without knowing that a later pass
turns its filtered inner into a secondary-index scan with a semi mask, and the lookup cost has no fixed per-probe
term. Native's equality-to-index rewrite is unconditional (legacy 129.3) and made q12 1.12x slower when introduced.

## What Changes

1. Give the enumerator the inner node's access path: a bare scan, a filtered scan, or a secondary-index scan with its
   estimated output. The index choice becomes cost-based (C27) instead of the unconditional rewrite.
2. Offer the lookup join over a filtered inner when it is cheaper than the index-scan hash join. Add a per-probe term
   to the lookup cost, calibrated on SF1.
3. Measure q01, q02, q04, q06, q12, q29 and the s-ic shapes against native and a same-tree noise cell, at t1 and t4.

## Impact

optimizer/cost-model (lookup-join conditions and cost, index choice), the planner's lookup-join candidates, and the
index-scan rewrite pass.
