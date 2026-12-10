## 1. Word-wise ASCII path

- [x] 1.1 `TextFunctions.asciiRun`: the ASCII scan eight bytes at a time, used by the grapheme functions' prefix scan and `SIZE`
- [x] 1.2 `AsciiCase`: the one ASCII case rule, by byte and by word; `ValueWriter.appendAsciiCase`; `LOWER`/`UPPER` copy an ASCII run once and map it by word
- [x] 1.3 `AsciiCaseTest`: word-wise equals byte-wise for every byte, length and word offset; the run stops at the first non-ASCII byte

## 2. Measurement

- [x] 2.1 `AsciiPathBenchmark` (JMH smoke, GC profiler) on AWS host B: word-wise against the change 156 per-byte loops
- [x] 2.2 Decision recorded in `design.md`; the path is kept only where it wins

## 3. Gates

- [x] 3.1 Support matrix, build manifest, `checkFormat`, `check` on AWS, Python tests, `openspec validate`
