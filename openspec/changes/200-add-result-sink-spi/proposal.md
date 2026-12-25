# Proposal

Draft stub (2026-12-24, maintainer request: "multiple sinks with the sole default in a core arrow and others are
plugins"); the maintainer places it in the order table.

Depends on: 014-add-public-api-and-jpms-modules (plugin boundary), 016-add-optimizer-rule-spi-v2 (the SPI pattern:
public extension point, built-ins on the same path, explicit registration and `ServiceLoader` discovery).

## Why

Every plan ends in one hard-wired sink. `PhysicalMapper` puts a root `ResultCollector` (`RESULT_COLLECTOR`) on every
plan. Each worker expands its factorized tuples (cross product of selected rows times multiplicity) into a
worker-local `RowBuffer` in Arrow layout. That expansion is the stage's only flattening, and its bytes count as
`RESULT` copies. Full buffers are cut into `ResultBatch`es and published through `ResultHolder` and
`ResultHandOff` to `ResultStream`, and the Python bridge exports them through the Arrow C Data Interface without a
copy. The hand-off already parks a worker mid-expansion when the consumer is slow and resumes it later, and it
validates the checkpoint fingerprint before publishing.

A second output format, such as Bolt's PackStream (draft 204), would today have to read `ResultBatch`es, so rows
would be flattened into Arrow buffers and then encoded again. A sink seam lets a format plugin expand the factorized
tuples straight into its own bytes: storage pages → execution vectors → format bytes, with no intermediate
`RowBuffer`.

## What Changes

- A public result-sink SPI with these per-worker steps: open with the output schema; consume a borrowed `DataChunk`
  or factorized `ResultSet`; flush at morsel end; combine; close. The ownership rules:
  - The sink borrows its input vectors and never retains them.
  - It leases its output under the memory manager's `RESULT` pool.
  - It counts its copies by a reason of its own.
- The factorized expansion, together with the block boundaries, the park and resume of the hand-off, and the
  fingerprint validation, is extracted from `ResultCollector` into a shared driver. A sink supplies only the
  per-row or per-block writer.
- The Arrow collector becomes the built-in sink and keeps being the default. It produces the same results, the same
  copy counts and the same batch limits.
- The accumulate role of `ResultCollector` (flat-column materialization under a dependent scan) stays internal and
  outside the SPI.
- `ResultHandOff` and `ResultStream` carry opaque output units: `ResultBatch` for Arrow, byte chunks for a format
  sink. Cancellation, finite waits and the end-of-stream outcome stay as they are.
- The sink is chosen per connection or statement through an option (for example `result.format`), and the mapper
  places it.
- A generated per-schema encoder kernel is allowed as a borrowed kernel behind the visible sink operator, built from
  the kernel emitter's typed IR only. It needs a decision record.

## Non-goals

- Any non-Arrow format in this change. A test-only sink proves the SPI.
- Any change to the Python package or the TUI, which stay on the Arrow C Data Interface.

## Open questions for the design

- Whether a format sink sees the factorization or only expanded row blocks. Fusion wants the factorization.
- How errors raised after some output was already handed off reach a format sink, so that it can end its stream
  cleanly.
- Contract surface: a closed result-format enum would need the maintainer's contract edit. An open registry keyed
  by name would not.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime`: result sinks and the hand-off.
- `main/client-session`, `main/arrow-export`: the Arrow sink as the built-in.
- `common/memory`: `RESULT` pool leases by format sinks.

## Impact

`processor` (collector, hand-off, mapper), `main` (session options), `codegen` (encoder kernels, if any).
