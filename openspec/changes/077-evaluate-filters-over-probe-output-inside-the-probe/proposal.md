# Proposal

Draft stub from change 054 (2026-12-20); the maintainer places it in the order table.

Depends on: 054-form-fused-stages-across-operators (candidate C7, bounded there).

## Why

A filter region over a flat-key hash probe's output runs once per probe output batch. On LSQB SF1 q5
(`id(tag1) <> id(tag2)` above the probe of the comment's tags) those batches hold about 5 rows each: 2.9M
batches, and the region's framing (selection refresh, mask, publish) plus its loop took 12 % of q5's CPU samples
(9 % framing, 3 % loop; AWS r7i host R, eager, 1 worker, async-profiler, one session, indicative). The filter's
interpreted and generated forms cost the same there, so the cost is per batch, not per row.

## What Changes

- Evaluate a single-region filter whose inputs are the probe's flat key and its payload or match columns inside
  the probe's match loop, before a match is emitted, as a scan owns its predicates; the probe reports the rows
  the filter drops.
- An upper bound first: the q5 filter moved by hand into the probe, against the 054 tree.
- Gate: LSQB SF1 and the LDBC join-heavy queries at 1 and 8 workers, eager and interpreted, with a HEAD-vs-HEAD
  noise cell and four forks.

## Impact

`processor` hash-join probe and physical mapper; `codegen` region binding.
