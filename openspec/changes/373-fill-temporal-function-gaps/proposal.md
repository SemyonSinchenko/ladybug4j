# Proposal: Temporal function gaps

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

Under the Spark reference (legacy 145): `strftime`/`strptime`, Spark functions without a native
name, a zone given as a column, and a `DATE` upper bound beyond native's two bounds (legacy 144,
145) are missing.

## What Changes

- The listed temporal functions with Spark semantics, the reference named per function.

## Capabilities

### Modified Capabilities
- `function/temporal`

## Impact

`function`, `binder`.
