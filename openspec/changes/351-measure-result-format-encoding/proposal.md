# Proposal

Status: draft stub from change 311 (2026-12-26). Unplaced.

Depends on: 311-extend-result-format-spi; a real non-Arrow format (draft 313, Bolt PackStream) is the
workload each item is measured on.

## Why

Change 311 left three result-format questions open because each needs a measurement against a real
wire format, not a code shape:

- **Factorized writer view.** A writer sees expanded row blocks. Letting it see the factorized
  groups, their selections and multiplicity would let a format encode a cross product without
  flattening it, at the cost of exporting `DataChunkState` and selections as SPI model.
- **Copy reason per format.** Plugin copies are reported only through the collector's
  `BYTES_COPIED` counter. A `CopyReason` member per format is a contract edit (maintainer-owned);
  a format-owned counter in the memory status is the alternative.
- **Generated per-schema encoder.** A kernel built from the kernel emitter's typed IR behind the
  visible sink, with a decision record in `docs/not-for-humans/kernel-decisions.md` and a measured
  win over the plain writer loop.

## What Changes

- Measure the Bolt writer of 313 on expanded blocks against a factorized prototype on cross-product
  and one-to-many results; adopt the view only on a measured win.
- Decide the copy accounting with the maintainer (contract edit or format counter).
- Prototype the generated encoder for the Bolt record shape and keep it only on a measured win.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime`: result formats.
