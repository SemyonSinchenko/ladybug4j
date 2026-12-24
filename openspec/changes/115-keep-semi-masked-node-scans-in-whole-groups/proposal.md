# Proposal

Draft stub from change 087 (2026-12-23); the maintainer places it in the order table.

Depends on: 087-split-every-node-table-by-default, 095-trim-the-fixed-costs-of-a-small-hash-join-build.

## Why

With 087's default (split every node table into about eight morsels per thread when more than one thread runs) and
095's sparse semi masks, LDBC SF1 regression q02 ran 1.14 and 1.18 of the tree before 081-100 at 4 and 8 workers
(AWS c7i host C, `gate-081-100-c4`, 2 rounds, noise twins 0.999 and 1.002), and 0.85 at 1 worker. Its Post scan is
driven by a semi mask of 2,364 posts; at 8 workers it ran 62 morsels against the tree before's 8, and its self time
was 0.38-0.69 ms against 0.30-0.67 (one profiled run each, three repetitions). Split against no split at 4 workers
measured q02 1.01 (`gate-081-100-c3`), and the tree with 095 but without the split ran q02 1.09 at 8 workers
(`gate-081-100-c2`), so neither mechanism alone is isolated at 8 workers. q12 rose 1.05-1.06 at 4 and 8 workers in
the same session.

## What Changes

- Attribute q02 and q12 at 8 workers: the split on and off, 095's sparse mask on and off (a measurement-only
  switch), noise twin, 4 rounds.
- If the split is the cost: keep a node scan driven by a semi mask whose marked offsets are few (the sparse form)
  in whole node groups, since the mask already skips most pages, and its morsels carry little work.
- If the sparse mask is: find its per-worker cost under several readers.

## Gate

LDBC SF1 regression at 1, 4 and 8 workers and LSQB at 8 workers against the tree before and the setting off; no
query worse than the noise band.
