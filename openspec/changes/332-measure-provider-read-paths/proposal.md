# Proposal

Status: draft stub from change 017 (2026-12-25): its performance items, moved out by the
maintainer ("performance part of 017 should be moved to the draft").

Depends on: 017-add-storage-provider-spi; 330 gives the first immutable non-native provider.

## Why

None of these was measured, and each needs a measurement before it changes code.

## What Changes

- Pinless reads for immutable providers, measured against pinned reads (pins were about 10 % of
  one-row batches; change 129.2 set the idea aside as a different page-access model, unmeasured).
- Segment kinds normalized at the provider boundary, so heap and native `MemorySegment`s do not
  meet at one kernel call site (`VectorView.EMPTY`, empty slices; unmeasured).
- An Arrow unsafe-access policy for buffers a provider hands in (bounds checking on or off).

## Capabilities

### Modified Capabilities
- `storage/provider-contract`, `storage/page-cache`.

## Impact

`storage`, `common.vector`, `processor` scans. Measured on AWS against a HEAD-vs-HEAD noise cell.
