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
