# Proposal

Draft stub from change 055 (2026-12-20); the maintainer places it in the order table.

Depends on: 055-reshape-plans-beyond-native-operators (candidate C18, design D1 and D3).

## Why

The join-order costs are native's cost terms. Forced plan switches of 013-2 (AWS c7i, SF1, indicative) show the
alternative plan winning on some queries and losing on others under one added term: a string-payload build penalty
took LDBC-shaped bi04 from 660 to 466 ms at 8 workers and ic04 from 79 to 50 ms, but ic06 from 4.0 to 5.5 s and ic12
from 173 to 432 ms. LSQB q2's intersection plan is costed cheaper (22.1M against 26.8M) and runs slower (2,561-2,643
against 2,436-2,550 ms at 1 worker over two rounds). The faster of two forced plans is a per-query bound of 30-40 %
on the winners; no single term reaches it without losing elsewhere.

## What Changes

- Candidate: cost constants per operator (build row, probe row, payload byte, extend edge, intersect candidate)
  fitted from measured per-operator self times of the per-operator profile over the LDBC, LSQB and scenario sets;
  the fitted model as an opt-in cost profile.
- Gate: plan changes and timings over the three sets at 1 and 8 workers against the native-cost plans and native,
  noise cell, four forks; a default only with no query worse than the noise band.

## Impact

`optimizer` (cost model, cardinality inputs), `benchmark` (fitting from profiles).
