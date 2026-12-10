# Design

## Context

Change 156's string functions handled ASCII byte by byte: `LOWER`/`UPPER` (`TextFunctions.changeCase`)
appended each byte through the case rule, and the grapheme functions' ASCII prefix scan (`ascii`,
used by `SUBSTR`, `ARRAY_EXTRACT`, `SIZE`, `REVERSE`) read one byte per step. `AGENTS.md` prefers
word-at-a-time bit manipulation in hot paths, and a new path must earn its place by measurement. On
2026-12-10 the maintainer asked whether the string functions have an ASCII fast path, and then
added this change after change 156.3.

## Goals / Non-Goals

Goals: a word-wise ASCII scan and case mapping with byte-identical results, kept only where a JMH
measurement shows a win.

Non-goals: Vector API flavors (a plain-Java single path needs no kernel decision record, since it
is neither a Vector API kernel nor a multi-flavor kernel); changes to native-observable results.

## Decisions

### D1. Scan

`TextFunctions.asciiRun(data, start, end)` loads unaligned little-endian `long`s and masks them
with `0x8080808080808080`; the first word with a high bit locates the first non-ASCII byte by
`numberOfTrailingZeros / 8`, and the tail is byte-wise. `ascii` (every grapheme function's prefix
test and `SIZE`) is `asciiRun == length`, so the scanned lengths, and with them native's observable
ASCII fast path, are unchanged.

### D2. Case mapping

`AsciiCase` is the one ASCII case rule (`map` per byte, used by `INITCAP` and the tails). Its
`mapInPlace` maps eight bytes per word: for ASCII bytes, `word + bias` never carries into the next
byte, so `(word + (0x80 - lo)) & ~(word + (0x7F - hi)) & 0x80..80` marks the letters in
`[lo, hi]`, and XOR with that mask shifted right by 2 toggles `0x20`. `changeCase` copies each ASCII
run once into the value writer (`ValueWriter.appendAsciiCase`) and maps it in place; non-ASCII code
points take the unchanged utf8proc path.

### D3. Measurement and decision

`AsciiPathBenchmark` (JMH `smoke`: 1 fork, 2 × 1 s warm-up, 3 × 1 s measurement, GC profiler) on
AWS host B (c7i, Intel Xeon Platinum 8488C, OpenJDK 25.0.4.1), 2026-12-10. One operation is a batch
of 2048 values; `mixed` holds one two-byte `é` per 32 characters. Baselines are change 156's loops,
copied into the benchmark.

| Benchmark | content | 8 B | 32 B | 256 B |
|---|---|---|---|---|
| `LOWER` per byte (µs/op) | ascii | 69.4 | 232.5 | 1789.1 |
| `LOWER` word-wise | ascii | 43.3 (1.6×) | 52.1 (4.5×) | 208.1 (8.6×) |
| `LOWER` per byte | mixed | 69.3 | 247.7 | 1743.6 |
| `LOWER` word-wise | mixed | 43.3 (1.6×) | 82.4 (3.0×) | 527.0 (3.3×) |
| ASCII scan per byte | ascii | 11.7 | 23.7 | 101.9 |
| ASCII scan word-wise | ascii | 2.9 (4.1×) | 9.1 (2.6×) | 73.0 (1.4×) |
| ASCII scan per byte | mixed | 11.8 | 24.5 | 23.7 |
| ASCII scan word-wise | mixed | 2.9 (4.1×) | 7.8 (3.1×) | 7.9 (3.0×) |

Allocation per operation stayed below 2 B for every case (no allocation per value). The word-wise
path wins every cell, so it is kept for both the scan and the case mapping. This is a smoke
measurement on the gate host, not a full benchmark conclusion.

## Risks / Trade-offs

- `INITCAP` keeps its byte-wise lower-casing pass (its first code point is upper-cased separately);
  it was not measured here.

## Gate record

`checkFormat` passed on AWS host B. `check` on host B failed only `checkDatasetManifest` (fails at
HEAD as well), `pythonTest` (no pytest on the host), and `common:allocationTest`'s
`SpillAllocationTest`, which is load-sensitive and passed when rerun alone; it does not touch code
of this change. The Python suite passed locally (850 passed, 1 skipped).
