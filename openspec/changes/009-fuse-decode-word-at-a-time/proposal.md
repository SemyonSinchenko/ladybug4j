# Proposal

Depends on: 005-add-continuous-benchmark-matrix, 006-add-scenario-workloads-beyond-joins (the Parquet-local decode part follows 019-add-parquet-reader).

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

Decode is the largest remaining cost in predicate-heavy extends, and the one experiment that tried
to fuse it measured a weak implementation, not the idea:

- Change 151.5: predicate decode is 38-58 % of extend time on the AML window and CASE shapes, and
  integer bit-packing is 57-74 % of that. Each cell comes from a single 150.0 profile with no
  second run. Its follow-up ("word-at-a-time unpack of whole runs, one unpack per column shared
  across stages") was written for the maintainer and never numbered.
- Change 135.21's fused decode: L1 eager 1.005, temporal large 0.983 (one run per level, 1 worker);
  L2 up to 2.05x slower, but it unpacked one value at a time and repeated the unpack per stage.
  135.25 D3 recorded that the benchmark did not cover the cases where fusion could pay.
- Bit-unpack today loads each source word once only for widths up to 18 (132; JMH smoke, one CPU:
  width 3 0.66, width 18 1.00, width 27 1.49, worse). Native uses `__fastunpack` for whole chunks
  (135.2.1 follow-up).
- The time-respecting step spends 57-60 % in relationship-column decode and 17-18 % in a level
  heapsort (150.1, async-profiler, temporal medium, 1 worker, one fork); neither lever was numbered.
- Arithmetic vector flavors were deferred (151.3 D4). In a JMH grid against the interpreter
  (135.22, one session) a vector flavor of nullable INT64 `+` ran at 0.44, and generated scalar
  DOUBLE `+` was 1.55x slower than the interpreter (1.02 with a vector flavor). A nullable add with
  10 % nulls was 8x slower than null-free (135).
- Word-wise string comparison definitions were an unnumbered follow-up of 160; 156.4 added
  word-wise ASCII scanning and case mapping only (JMH smoke AWS: LOWER 1.6-8.6x, scan 1.4-4.1x).
- AGENTS.md says code generation must not replace storage decoding; a decode kernel shared with a
  fused stage needs that rule stated precisely (a borrowed kernel behind the visible scan).

## What Changes

- Word-at-a-time unpack of whole bit-packed runs for all widths, decoded once per column and
  shared by every stage of the extend or scan that reads it.
- Fused stages that consume decoded runs directly where the measurement shows a win; the same
  shape for provider-local decode of Parquet pages (019).
- The step-column decode and a radix or counting level sort for the time-respecting step, if the
  matrix confirms their share.
- Arithmetic vector flavors (nullable INT64 and DOUBLE `+` first) under the kernel-decision record
  rule; word-wise string comparison definitions.
- Generated selection output kept in its produced form instead of forced ALL -> INDEXED per batch
  (21, relaxation allowed with a measurement).
- The interpreter's AND over 64-lane words (105, dropped unmeasured).
- Dense speculative evaluation of fallible nodes in fused stages (135.15 D2.1).
- A flat single value without a domain-wide offsets window (132.1, 135.1 E4: checkedMultiply
  15.1 % and reset 10.5 % of q17).
- `Column`, `Pairing` and string dictionaries built per chunked group per scan move to reusable or
  off-heap state (130.1).
- Dominance across levels in the time-respecting search (150.1).
- Coverage required for any verdict: selectivities from 1 % to 50 %, several columns, ALP and
  dictionary codecs, AML shapes, more than one worker, scales up to SF10.

## Non-goals

- Encoded-domain predicate evaluation beyond what the matrix asks for; plan changes (018).

## Capabilities

### Modified Capabilities
- `storage/native-ladybug`: run-level unpack.
- `codegen/fused-stages`, `codegen/kernel-emitter`: decoded runs as stage input, vector flavors.
- `architecture/engine-contracts`: where generated code may sit relative to storage decode.
- `function/strings`: word-wise comparison definitions.
- `graph/time-respecting-expansion`: step decode and level sort.

## Impact

`storage` (`BlockUnpack`, column readers), `codegen`, `function`, `graph`, `benchmark` (JMH cases).
