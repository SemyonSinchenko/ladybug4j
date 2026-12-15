# Design

## Context

The proposal lists about twenty mechanisms. This first pass is scoped by the 2026-12-15 attribution of the tree
after 007 and 008 (plan `attribution-009`: AWS c7i.4xlarge, C1E/C6 off, scenario `medium` and the LDBC SF1 string
queries, 1 worker, warm, async-profiler CPU 1 ms, 20 s windows) and by the scenario timings of the same session
(native v0.22.1 against Ladybug4j, 1 worker, 2 rounds): geomean 0.48 of native over 37 queries, with the losses
`node-double` 5.85, `edge-case-sum` 2.75 (interpreted; adaptive 0.65 in 006), the dense 10 % hub filter at depth 1
2.57, `node-bool` 2.46, `edge-group-channel` 2.24, `node-deep-int` 1.76, `str-lower-utf8` 1.43, `str-edge-contains`
1.26. LDBC q17 and q19 are above 2.0 at SF10 after 007 (handed over by 007).

Where the time goes (share of samples):

| Query | Cost | Share |
|---|---|---|
| node-double | `MemorySegment.copy` overlap check per ALP exception (`patchAlpExceptions`) | 19.9 % (+14 % in the patch loop) |
| edge-case-sum | `Validity.fillRange` from `resetForBatch` per evaluated expression node | 19.7 % |
| hub-sparse-1e-1-d01 | bit-unpack (`decodeValues`, `BlockUnpack.unpack20x8`, `unpack21x8`) | about 15 % |
| hub-sparse-1e-1-d01 | `Validity.fillRange` (constant null codec, decode spans) | 6.7 % |
| node-bool | `Column.copyRanges` (dictionary strings), `ScalarFunctions.compareBytes` | 20.9 %, 13.7 % |
| q19 | `ValueVector.commitUtf8` + `TableColumnGather.writeStringWindow`, both O(output window) | 26.5 % |
| q05, str-edge-contains (005) | `StringKernels.contains` byte by byte | 21 % |

## Decisions

### D1. Validity fills by byte masks and words

`Validity.fillRange` wrote the unaligned edges of a range bit by bit (up to 126 read-modify-writes through checked
segment accesses); every expression node resets its result validity per batch. A partial first or last byte is now
one masked write, whole bytes up to a word boundary are single writes, the rest whole words; no byte outside the
range's bytes is touched, so exact-size bitmaps stay safe.

### D2. Sparse UTF-8 commit

A probe's string payload is written over the probe chunk's whole window while few positions match: the producer
filled every gap offset and `commitUtf8` read every entry back to check it. `ValueVector.commitUtf8Sparse(window,
positions, count)` takes the producer's end offsets at the written positions only, writes the gaps as empty values
and checks only the written entries: one store pass over the window instead of a store and a load pass.
`TableColumnGather.writeStringWindow` uses it.

### D3. ALP exception values by typed access

`patchAlpExceptions` copied each 4- or 8-byte exception value with `MemorySegment.copy`, whose overlap check was 20 %
of `node-double`; the values are written by one typed little-endian access (bulk copy kept for other widths).

### D4. Word-at-a-time string order and `CONTAINS`

`ScalarFunctions.compareBytes` (the single definition of native `string_t` order) compares eight bytes per step and
decides at the first differing word by its byte-reversed unsigned order. `StringKernels.contains` finds candidate
starts eight at a time (the needle's first byte broadcast, the zero-byte test over the XOR, false positives rejected
by the full compare) before the per-candidate compare.

### D5. Not in this pass

Run-level bit-unpack for widths above 18 (generator, C1 register-pressure history of legacy 132), fused filter then
lazy decode, vector arithmetic flavors, string layout (`Utf8View`), zone maps beyond integers, the time-respecting
step, the tiny-domain aggregate of `edge-group-channel` (a 013 candidate), dictionary-string page pins: each keeps
its proposal item and evidence; re-ranked with the profiles of this pass's gate.

## Gate

Scenario `medium` (all 37 queries) at 1 worker and LDBC SF1 and SF10 regression set at 4 and 8 workers, this tree
against the 008 tree and native in one session per host, 4 rounds, noise twin; per-query view of the queries named
above; q17 and q19 at SF10 against 2.0.

## Results

Scope: AWS c7i.4xlarge (scenario `medium` on one host, LDBC SF1 on another) and r7i.4xlarge (LDBC SF10), C1E/C6 off,
Temurin 25.0.4.1, interpreted, warm, 4 rounds of one fork per cell, this tree against the 008 tree and native
v0.22.1 in one session per host, noise twin.

| Plan | Workers | This tree | 008 tree | Noise twin |
|---|---|---|---|---|
| Scenario medium, 37 queries | 1 | 0.48 | 0.48 | 1.00 (0.87-1.09), stable |
| LDBC SF1, all / fixed / data | 4 | 0.81 / 0.84 / 0.72 | 0.82 / 0.85 / 0.72 | 0.98 (0.96-1.01), stable |
| LDBC SF1, all / fixed / data | 8 | 0.67 / 0.66 / 0.71 | 0.67 / 0.66 / 0.72 | - |

Per query, this tree / 008 tree (Ladybug4j / native): `edge-case-sum` 2.40 / 2.75 (D1), dense hub filter at depth 4
1.83 / 2.04 and 1 % filter at depth 1 0.81 / 0.90 (D1), LDBC q19 at SF1 / 8 workers 1.17 / 1.39 (D2);
`node-double` 5.69 / 5.87 (D3 removed the overlap checks but the decode itself remains), `node-bool` 2.46 / 2.49
and the string queries within noise (`str-contains-unique` 1.04 / 1.11, `str-edge-contains` 1.32 / 1.27). The
pass is a set of narrow wins with no regression outside the noise band; the scenario's large losses (`node-double`,
`node-bool`, `edge-group-channel`) stay with the items of D5.

