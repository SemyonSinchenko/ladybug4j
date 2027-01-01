# Proposal: Fuse string results of CASE and COALESCE

Status: draft stub from change 420 (2026-12-28); scope to be designed. Codegen block (placed on
2027-01-01); its gate includes the string queries of the compute workload (442).

## Why

custom/boolean b2, b4 and b5 return or group by a `CASE` (or `COALESCE`) with a `STRING` result,
which stays scalar ("CASE result is not fixed-width"). In the snb-finbench-custom run, eager mode
gave b2 and b4 no gain (laptop SF0.1: b2 about 85-93 ms, b4 about 92-104 ms in both modes).

## What Changes

- A fused `CASE`/`COALESCE` whose result is a `STRING` chosen from its operands (columns or
  constants) writes a selection of borrowed views or an offsets+data output under the borrowing
  ABI, with no per-row object.
- Measure b2, b4 and b5 in both modes.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("CASE forms that stay scalar")

## Impact

`codegen`.
