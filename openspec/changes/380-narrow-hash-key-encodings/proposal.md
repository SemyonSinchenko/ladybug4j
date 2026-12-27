# Proposal: Narrower hash key encodings

Status: draft stub from change 321 (2026-12-27), split from the original value-keyed-join stub;
scope to be designed.

## Why

Distinct and hash state store an INTERNAL_ID key in 16 bytes; change 124.7 measured b02 medium
distinct state above 4 GiB. Value-keyed joins (321) also hash and compare value keys one probe tuple
at a time, without the generated key hash stages and run heads that ID keys get.

## What Changes

- INTERNAL_ID keys of one table in 8 bytes, chosen from exact build facts.
- Measure generated key hash stages and batched lookups for value keys; keep them only on a
  measured win.

## Capabilities

### Modified Capabilities
- `processor/hash-table`, `processor/id-hash-join`

## Impact

`processor`; memory of distinct-heavy queries.
