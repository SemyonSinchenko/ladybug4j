# Proposal

Status: draft stub split from change 015 on 2026-12-25. Change 015 made `codegen`, `tools` and the
Vector API optional; JFR events and the regex engine were left for this change.

## Why

JFR events are emitted from `processor`, `main` and `codegen`, and `jdk.jfr` is absent from some
runtimes (native image, Android, minimal jlink images). Regex functions bundle `re2j` and its
Unicode tables into every distribution, although most queries never use them.

## What Changes

- `requires static jdk.jfr`, with every event emission behind one presence check, and a launch
  without the module in the module-path smoke.
- Regex functions in an optional module: the binder refuses them with a stable unsupported-feature
  error when it is absent, before any execution.
- Python export path: whether `ArrowExport` and `ClientSession` become an optional module.

## Capabilities

### Modified Capabilities
- `main/observability`, `function/strings`, `project/build`.

## Impact

`processor`, `main`, `codegen`, `function` (regex), `binder`, module descriptors, smoke tasks.
