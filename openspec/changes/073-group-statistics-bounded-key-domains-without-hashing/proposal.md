# Proposal

Draft stub from change 049 (2026-12-19); the maintainer places it in the order table.

Depends on: 049-aggregate-small-key-domains-without-hashing (design D1).

## Why

049 serves the group handles of one aggregate key from a per-worker table when the key type bounds the domain to at
most 256 values (`BOOL`, `INT8`, `UINT8`), skipping hashing and the directory probe. Keys of wider types often have
small domains too: an `INT32` or `INT64` column whose chunk statistics give a dense range (a status code, a year, a
small enum stored as an integer), or two small keys together. Those still hash. The 049 A/B (design TIMING-049)
measures what skipping costs and saves for typed domains; whether a statistics-bounded range pays the per-batch
bound check is not measured.

## What Changes

1. Planner statistics (chunk min/max of the key column) or a per-batch min/max check admit an integer key whose range
   fits a bounded handle table; a value outside the range takes the hash path for that batch, as a missing handle
   does in 049.
2. Optionally two small keys combined into one index.
3. Measured on the 005 matrix against 049 with a HEAD-vs-HEAD noise cell, four forks, including a range that does
   not fit, so the fallback's cost is visible.
