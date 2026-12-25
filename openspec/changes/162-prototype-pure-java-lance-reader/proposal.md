# Proposal

Status: draft stub from change 030 (2026-12-25), which settled the Lance question from the code
shape only (design L1 to L3) and left the measured part open.

Depends on: 022-add-parquet-reader, 030-decide-lance-and-remote-io (maintainer answer to Q1).

## Why

A Lance provider must not bring native code into the engine. Whether a pure-Java reader of the
Lance file format is affordable is unknown: format coverage, decode speed, jar size and effort were
never measured.

## What Changes

- A prototype reader of the Lance file format, pinned to an upstream release, over a small
  committed fixture written by that release with its manifest, behind a standalone
  `StorageProvider`.
- Measured against the JNI SDK on the same fixture: coverage, decode speed, jar size and effort,
  with the scope of each number stated.
- A recommendation: ship, narrow, or drop Lance.

## Non-goals

- Lance tables inside native catalogs (030 Q2); writes; object storage (157).

## Capabilities

### New Capabilities
- `storage/lance-provider` (if the prototype is kept).

## Impact

`storage` or a new optional subproject, `fixtures`.
