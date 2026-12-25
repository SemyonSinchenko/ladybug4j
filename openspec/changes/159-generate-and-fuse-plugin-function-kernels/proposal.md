# Proposal

Status: draft stub from change 018 (2026-12-25), which shipped the function SPI as code shape only:
plugin scalar overloads run through one generic method-handle kernel and are never fused or folded.

Depends on: 018-add-function-spi.

## Why

Plugin functions should eventually run like built-ins: generated loops, fusion into stages, the same
cache-key and fingerprint discipline. 018 left these open, and its proposal asked for measurements
that the code-shape scoping deferred.

## What Changes

- Interpreter kernels for plugin definitions generated at load time through the kernel emitter,
  measured against the generic `PluginKernel` and against build-time kernels of equal definitions.
- Fused plugin calls: the stage emitter resolves a plugin definition's class and method instead of a
  simple name in `function.kernel`, with the generated-code safety rules (typed constant slots, no
  user text) and a stated trust model.
- The definition-shape check (no allocation, no throw) at registration, from bytecode.
- Fingerprints from bytecode for plugin definitions; every plugin library's name, version and
  fingerprint, and the missing inputs (semantic settings, `maxSourceChars`, `VectorOps.VERSION`, the
  definition owner) in the stage cache key.
- More plugin types (`STRING`, `BOOL`, temporal, nested) and parameters, other null rules, and bind-time
  folding of deterministic plugin calls.
- From change 019: generated and fused updates for plugin aggregates (019 keeps them interpreted),
  a bulk update for a value with multiplicity (019 calls `update` once per unit), and variable-width
  or multi-column plugin aggregate state in the operator's Arrow-shaped layout.
- An idea record for `javax.tools` UDFs with Java bodies (change 135.25 D4), not an implementation.

## Capabilities

### Modified Capabilities
- `function/registry`, `codegen/kernel-emitter`, `codegen/fused-stages`, `binder/query-binding`,
  `processor/hash-aggregate`.

## Impact

`function`, `expression`, `codegen`, `binder`, `processor`.
