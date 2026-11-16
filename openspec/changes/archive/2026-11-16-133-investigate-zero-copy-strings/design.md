# Design

## Context

- Storage: native `v0.22.1` gives every segment of a string chunk its own dictionary (index,
  offset and data sub-chunks); `Column` resolves indexes only in their segment's dictionary.
- Rules that bound the options (AGENTS "Arrow, FFM, and mapped storage"): mapped pages are
  read-only borrowed storage; a zero-copy view needs proven layout, byte order, alignment,
  validity, lifetime and snapshot safety; exported buffers are never mapped pages; one
  Arrow-compatible physical layout for execution; one definition per operation.
- Evidence: change 124.15 profiles (the string copy path about 13 % of Java samples).

## Decisions

### D1. Prototype each option on one path

String column scan into each layout, then `=` and `CONTAINS` and a hash-join key on it, in JMH
over typed `small` string columns and the LDBC comment and post columns; time and allocation per
operation, and the page-pin count the batch holds.

### D2. Lifetime is the deciding risk

An option that references page memory must show how the batch's leases keep the frames valid,
how many frames a batch can pin at most, what eviction does under a small page cache, and that a
checkpoint fingerprint change still fails the stream.

### D3. Decision record

Per option: win on the profiled queries, cost (kernel and export work, layouts to support),
lifetime risk; the decision and the follow-up scope go into this design.

## Evidence (2026-11-16)

### E1. Where string decode time goes now

async-profiler cpu of the 132 tree (change 132's profiles; AWS c7i, LDBC SF0.1, one worker, steady
state, execution samples only). `Column.scanStrings` is 11.5 % of q02, 5.8 % of q04, 4.2 % of q09,
27.9 % of q17 and about 0 on the other six profiled queries, down from about 13 % of all ten in
124.15. It splits into resolving rows to byte ranges (`resolveStrings`: q02 7.1 %, q04 2.1 %, q09
1.5 %, q17 14.2 %) and copying the bytes (`copyStrings`: 3.8 %, 3.0 %, 2.3 %, 12.7 %). q17's share is
the one-row primary-key lookup copying each value into a flat output whose window spans the whole
2,048-row domain (change 132.1), not the layout.

### E2. Dictionary repetition is low where it matters

Rows per dictionary entry, summed over the segments of LDBC SF0.1: `Person.firstName` 2.6 and
`lastName` 3.1 (the equality filters of q02, q04, q09); `Post.content` 8.8, almost all of it empty
strings of image posts, while its text is unique (about 116 bytes per entry); `Comment.content` 3.0;
`Tag.name`, `Organisation.name`, `Place.name`, `Forum.title` 1.0-1.07. Only columns no hot query
reads repeat heavily: `gender` 764, `browserUsed` 306-15,104, `language` 22,617, `type` 487-3,978.

### E3. What each consumer needs (task 1.1)

About 50 main-source files touch UTF-8 vectors. Nearly every reader takes one `(segment, start,
length)` per row through `utf8Start`/`utf8End`, so a different read side is mechanical. The coupling
is on the write side and in shortcuts: about 40 producer sites and 20 raw-offset readers and
writers; range copies (`Utf8Values.copyRange`, `StringMorselKernels.decide`) that assume contiguous
data and monotonic offsets; `ValueWriter` requiring one source segment per slot; zero-copy Arrow
export as `large_utf8` from `RowBuffer`; and storage values that may straddle pages, pinned only
during the copy. Hash join and aggregate keys need content hashes across dictionaries, so codes can
replace hashing only within one segment. Sorting already uses a 12-byte prefix (`encodeOrderKeys`),
and MIN/MAX state is already a 16-byte view entry (`PartitionStrings`).

## Decision (D3, 2026-11-16, under the maintainer's standing authorization)

Keep the offsets-and-data layout; no prototype of A, B or C was built, because E1-E3 bound their
gains below their cost:

- **C, bulk copy per segment:** saves copies only for repeated entries (E2: under 3x on the hot
  columns, and the repeated `Post.content` entries are empty); at most part of `copyStrings`
  (3-4 % of q02, q04, q09).
- **A, dictionary vectors:** evaluates a predicate once per entry, a 2.6-3x saving on the name
  filters, and is the evaluation strategy of change 150, which owns it for low-cardinality columns;
  as a vector layout it needs every producer, hash and export path to accept codes (E3).
- **B, view vectors:** saves the byte copy (at most `copyStrings`), needs page pins held by batches,
  a copy for values straddling pages, and Arrow `Utf8View` export or a counted copy; the largest
  lifetime risk (D2) for the smallest measured share.

The larger costs are elsewhere and are recorded as follow-up scope for the maintainer: resolving
rows to byte ranges (`resolveStrings`, 7.1 % of q02), and q17's flat lookup output (change 132.1).
D2's requirement that a checkpoint fingerprint change fails the stream no longer holds since change
131.1 validates once per query; a page-referencing layout would instead have to hold its pins under
the same once-per-query rule.
