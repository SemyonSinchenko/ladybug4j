# Proposal: Scatter variable-width to-one properties

Status: draft stub, from change 438 (2026-12-30). Not implemented; unplaced.

## Why

Change 438 marks an extension to-one (`ToOneExtensions`) only when it has no pushed relationship
predicate and reads only fixed-width, Boolean or internal-ID relationship properties, and only in a
`MATCH`. Three forms stay flattening:

- a to-one extension reading a string or list relationship property (`ToOneColumns` scatters only
  fixed-width slots; a variable-width scatter needs offsets and a data buffer per bound batch);
- a pushed relationship predicate (it stays a `Filter` above today; evaluated on the decoded slots
  before the scatter it would narrow the same selection);
- `OPTIONAL MATCH` over a to-one relationship: the same columns, null for a bound node without a
  neighbour, and no narrowing of the bound selection.

LDBC foreign keys with such forms: `REPLY_OF` under `OPTIONAL MATCH` (ic/bi reply chains),
`HAS_CREATOR` with `creationDate` filters on the relationship side in stores that keep it there.

## What Changes (candidate)

Extend the to-one scan path with a variable-width scatter into worker-local vectors of the bound
group, predicate evaluation on the decoded slots, and an optional form that writes nulls and keeps
the selection. Each form under the same rule, with its own tests and the change 438 gate queries.

## Gate

The change 438 gate plan's cells (LDBC regression and shapes, 1 and 8 workers) plus the queries
with these forms; no cell worse beyond noise.
