# Proposal: Unicode profiles

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

Native uses utf8proc 2.4.0 tables (Unicode 12.1) for case mapping and normalization; other storage
providers have no reason to keep that version (legacy 156).

## What Changes

- utf8proc 2.4.0 tables for the native oracle profile; JDK Unicode behind a profile for other
  providers.

## Capabilities

### Modified Capabilities
- `function/strings`

## Impact

`function` string kernels.
