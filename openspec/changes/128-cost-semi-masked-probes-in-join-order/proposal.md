# Proposal

Draft stub from change 111 (2026-12-24); the maintainer places it in the order table.

Depends on: 111-cost-joins-by-estimated-batches-and-bytes (design D1, D3).

## Why

Join-order enumeration costs a probe side in full, even when the semi-mask optimizer will later let the build mask
the probe's node scan. Change 111's batch-and-byte profile scales such a probe by the build's share of the node
table, and that term alone moved ic12's estimated ratio from a tie to a clear preference. The magnitude was wrong
until the term was restricted to the probe's root scan. Native's terms have no such term.

## What Changes

Add the semi-mask share of change 111 (scoped to probe pipelines rooted at a scan of the key's node, under the
semi-mask optimizer's own condition) to native's sum of cardinalities as an opt-in term. Measure it on its own over
the five forced-plan pairs and the LDBC and LSQB plan changes it causes.

## Impact

optimizer (join-order cost). Opt-in until a gate passes.
