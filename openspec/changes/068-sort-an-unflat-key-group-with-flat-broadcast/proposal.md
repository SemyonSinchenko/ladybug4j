# Proposal

Draft stub from change 043 (2026-12-17); the maintainer places it in the order table.

Depends on: 043-cut-one-row-batch-decode-and-view-costs (opt-in rule `BatchFlatMatches`).

## Why

Native flattens every order-by key group when the order-by input has more than one factorization group
(`OperatorSchemas.orderByFlattens`). After 043's `BatchFlatMatches`, LDBC-shaped ic09 (`... RETURN f.ID, c.ID,
c.creationDate ORDER BY c.creationDate DESC, c.ID LIMIT 20`) probes 1.53M comments into 10.46M matches that now
leave the probe unflat, but its sort keys are in the batched group, so a FLATTEN feeds TOP_K one row per batch again.
Evidence (043, AWS c7i.4xlarge host C, C1E/C6 off, LDBC SF1, one cold profiled run, 16 workers, indicative): TOP_K
self time 10.8 s of the final pipeline's 28.0 s CPU over 10.46M one-row batches, about 1 µs per row.

Making `BatchFlatMatches` a default also needs LDBC-shaped ic02 explained: `smoke-043b-ldbc-shapes-sf1` (043, host C,
C1E/C6 off, SF1, warm, 2 rounds, no noise cell, indicative) measured it 1.18 slower at 1 worker and 1.15 slower at 4
workers with the rule on, while ic05, ic06 and ic09 ran 0.31-0.59 of the rule-off time.

`OrderBySink` already reads a row chunk with flat chunks beside it, but only when the input has one unflat group and
no flat payload; flat positions are one-element arrays.

## What Changes

- Beyond native: an order-by whose keys all lie in one unflat group, every other group in scope being flat, keeps
  that group unflat; its output is one unflat group; the sink broadcasts each flat chunk's position over the batch's
  rows for key encoding, the top-k boundary filter and payload storage.
- As an opt-in rule or as part of `BatchFlatMatches`, decided by measurement: ic09 and the LDBC regression set at 1
  and 4 workers, rule on and off, HEAD-vs-HEAD noise cell, four forks.

## Impact

`planner` (order-by flatten and schema rules), `processor` (order-by sink, mapper).
