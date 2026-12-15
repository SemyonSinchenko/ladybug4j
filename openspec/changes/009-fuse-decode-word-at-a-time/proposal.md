# Proposal

Depends on: 005-add-continuous-benchmark-matrix, 006-add-scenario-workloads-beyond-joins (the Parquet-local decode part follows 022-add-parquet-reader).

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

## Evidence from the change 005 session (2026-12-13/14)

Scope: AWS c7i.4xlarge, C1E/C6 off, tree 7e4c7998, async-profiler CPU on warm 1-worker forks (LDBC SF1, scenario
`medium`); ratios from plans `ldbc-sf1` and `scenario-nodes`/`scenario-edges` (4 forks, native same session).

- Decode-bound scans lose by large factors: scenario `node-double` (one DOUBLE expression over 2M accounts) 8.6-8.9x
  native, `node-bool` 2.8x; the dense 10 % hub filter 2.1-2.8x at depth 1-4. In `node-double` 51 % of samples are
  `PagePins.pin` (a page pin per decoded value), `Column$Segment.decodeValues` 11 %, `Codecs$Alp.decode` 4 %; 007
  takes the per-value pinning (cause 4), this change the decode itself, ALP included.
- Bit-unpack and per-value decode stay visible after that: `IntegerBitpacking.unpackTail` 7-11 % (LDBC q01, q13, hub
  filter), `decodeValues` 6-13 % (LSQB q4, scenario relay), `BlockUnpack.unpack11x8` 3-10 % (q20).
- Selection and validity work around kernels: `KernelLoops.appendPositions` 10-19 % (q20, dense hub filter),
  `Validity.fillRange`/`storeWord` 7-25 % (hub filter, `edge-case-sum`), `CommittedVisibility.visiblePositions` 5-8 %
  (q20, hub ladder), `ChunkedNodeGroup.dropIrrelevantSegments` 5 % (q20); `AbstractMemorySegmentImpl.checkBounds`
  5-12 % across scans. The listed "generated selection output kept in its produced form" and "AND over 64-lane
  words" items address part of it.
- Strings: `StringKernels.contains` 21 % of LDBC q05 and of scenario `str-edge-contains` (native `Find::find`
  1-3 %), `ScalarFunctions.compareBytes` 12-16 % (q06, `node-bool`), `lower()` over UTF-8 1.47x native.
- Code generation pays where expressions are deep, not where decode dominates: `edge-case-sum` 2.76 interpreted
  against 0.65 adaptive, `node-case` 1.26 against 0.49, temporal class A/B 0.63 against 0.48; decode-bound cells
  are equal in every mode.

## Handed over by 007 (2026-12-15): string payloads that grow with scale

007's gate (AWS, 4 rounds, LDBC regression set, Ladybug4j / native at 4 / 8 workers) left four queries whose ratio
grows from SF1 to SF10, all carrying strings through joins or grouping by a string carried through a hash join:
q07 1.23 -> 1.98 (4 workers), q17 1.44 -> 2.06, q19 1.61 -> 2.44 (2.36 at 8 workers), q27 0.51 -> 1.48. q17 and q19
are the only LDBC data queries above 2.0 after 007. Profile at SF1 (1 worker): q19 `TableColumnGather.writeStringWindow`
13.8 % and `ValueVector.commitUtf8` 13.8 %, both O(output window) per batch, plus `StringKernels.contains` 3.5 %;
q17's per-row fills were removed by 007 (18.7 -> 1.2 %). 007's design D9 had promised the narrowest fix of a query
left above 2.0 in 007 itself; it moved here because the cause is string layout and payload decode. The FD-based
rewrite that drops the string group key from join payloads is 013 C28. Gate addition: q17 and q19 below 2.0 at SF10,
and the four queries' SF1 -> SF10 drift within the noise band.

## What Changes

- Word-at-a-time unpack of whole bit-packed runs for all widths, decoded once per column and
  shared by every stage of the extend or scan that reads it.
- Fused stages that consume decoded runs directly where the measurement shows a win; the same
  shape for provider-local decode of Parquet pages (022).
- Fused filter, then lazy decode: one generated stage evaluates a scan's or extend's conjuncts over the decoded
  predicate columns, and only then are the remaining projected columns decoded at the survivors. Today the late
  materialization of scan predicates (`storage/provider-contract` "Scan predicates with late materialization")
  runs one stage per conjunct, interpreted for node scans and generated only for an extend's owned conjuncts,
  and filters above the scan do not narrow what the scan decodes.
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
- Loop-shape rules for the emitter and the hand-written hot loops, checked by a JIT-log test or benchmark: segment
  bounds, alignment and session checks still run per access in hot loops (`checkBounds` 5-12 % of scans,
  `isAlignedForElement` 23 % of LDBC q08 through `SemiMask.word`, `checkValidStateRaw` 6 % of q11, itable stubs
  4.8 % of scenario `edge-case-sum`; 005 session). Rules: local final segments, long counted loops, unaligned
  layouts where alignment is not proven, no interface call inside a loop.
- Revisit the string layout (decision status revisit, legacy 133: offsets and data only, no dictionary and no
  `Utf8View`, judged on LDBC SF0.1 with no prototype). Native compares strings through a 12-byte inline prefix;
  Arrow's `Utf8View` keeps the one Arrow-compatible layout and offers the same prefix. 005 evidence:
  `compareBytes` 12-16 % (LDBC q06, scenario `node-bool`), `StringKernels.contains` 21 % (q05,
  `str-edge-contains`), string payloads through joins 30-40 % of LDBC-shaped bi02 and bi04.
- Zone maps beyond integer-form columns (decision status revisit, legacy 126 D4: float, string and 128-bit bounds
  unused until their native format facts are verified at the tag); the scenario's DOUBLE filter (8.6-8.9x native)
  scans every chunk.
- Coverage required for any verdict: selectivities from 1 % to 50 %, several columns, ALP and
  dictionary codecs, AML shapes, more than one worker, scales up to SF10.

## Non-goals

- Encoded-domain predicate evaluation beyond what the matrix asks for; plan changes (013).

## Capabilities

### Modified Capabilities
- `storage/native-ladybug`: run-level unpack.
- `codegen/fused-stages`, `codegen/kernel-emitter`: decoded runs as stage input, vector flavors.
- `architecture/engine-contracts`: where generated code may sit relative to storage decode.
- `function/strings`: word-wise comparison definitions.
- `graph/time-respecting-expansion`: step decode and level sort.

## Impact

`storage` (`BlockUnpack`, column readers), `codegen`, `function`, `graph`, `benchmark` (JMH cases).
