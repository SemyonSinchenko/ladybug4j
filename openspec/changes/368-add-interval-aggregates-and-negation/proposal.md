# Proposal: INTERVAL aggregates and negation

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

`INTERVAL` `SUM`, `AVG`, negation, fractional multiplication and remainder are unbound because
native lacks them (legacy 144); Spark, the temporal reference since legacy 145, has several.

## What Changes

- `SUM`, `AVG` over `INTERVAL` and `-interval`, following Spark semantics where native has no
  behaviour, with the reference named in the design.

## Capabilities

### Modified Capabilities
- `function/temporal`, `processor/hash-aggregate`

## Impact

`function`, `processor` aggregates.
