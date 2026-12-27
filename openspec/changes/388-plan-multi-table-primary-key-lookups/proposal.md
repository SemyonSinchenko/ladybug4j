# Proposal: Primary-key lookups over several node tables

Status: draft stub from the benchmark analysis of 2026-12-27; scope to be designed.

## Why

`(m:Post:Comment {id: $messageId})` is the standard LDBC message lookup (SNB Interactive is4, is5,
is6, is7 and ic7 in the ladybug4j-benchmark project). A primary-key scan requires a single-table
node (`PlanValidator.checkPrimaryKeyScan`), so a two-table node scans both tables in full and
filters. On the local SF0.1 profile of is6 that scan takes 2.5 ms for one row; at SF1 the tables
are ten times larger. Neo4j answers is4, is5 and is6 in 0.4 ms at SF1 (run `aws-all-main`).

## What Changes

- Plan a primary-key equality on a multi-table node as one index lookup per table (a union of
  single-table primary-key scans, or a primary-key scan that probes each table's index), when every
  table's primary key is the compared property with the same type.
- Check what native does for this shape and record the difference if Ladybug4j plans better.

## Capabilities

### Modified Capabilities
- `planner/logical-query`, `processor/relational-operators`

## Impact

`planner`, `processor`; five SNB Interactive queries.
