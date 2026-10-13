# Tasks

## 1. Native evidence and fixtures

- [x] 1.1 Verify the exact Ladybug `v0.21.1` source revision or released oracle binary before fixture generation, and record its URL/SHA-256, reported version, ABI, compiler, endianness, geometry, checksum mode, and generator command in the version-47 fixture manifest; verify the manifest checker rejects an unpinned or mismatched oracle.
- [x] 1.2 Re-derive and record the version-47 primitive and page-zero/header layouts from pinned native source and generated fixture offsets, including every source path, field offset, size, tag encoding, and supported-boundary assumption; verify a ledger test fails for a missing source/fixture reference.
- [x] 1.3 Add reproducible native fixtures for primitive boundary values, empty/non-empty containers, valid headers, corrupt magic/version/ranges, truncation, and arithmetic overflow; verify fixture checksums and manifest metadata before Java compatibility tests consume them.

## 2. Bounded primitive compatibility

- [x] 2.1 Implement the common bounded little-endian cursor and checked addition/multiplication, range, UTF-8, element-count, and allocation-limit validation; verify focused tests cover slices, unaligned starts, every truncation prefix, oversized lengths, and overflow without out-of-range access or unbounded allocation.
- [x] 2.2 Implement fixture-backed version-47 codecs for the confirmed integer, boolean, enum, floating-bit, UUID/int128, string, vector, optional, and polymorphic-tag encodings; verify every supported primitive round-trips to byte-identical golden bytes and unknown tags/malformed required UTF-8 fail deterministically.
- [x] 2.3 Register the format codec support scope and stable invalid-format/unsupported-version diagnostics in the stage-02 support metadata; verify registry tests reject ordinal-derived encodings and that out-of-scope types fail before decoding guessed bytes.

## 3. Read-only page access

- [x] 3.1 Implement checked version-47 page geometry, `PageRange`, and file-offset construction with explicit overflow and file-bound validation; verify valid/subrange, impossible, and overflow fixtures never form an out-of-bounds read.
- [x] 3.2 Implement the read-only positioned page source and bounded range lease contract with idempotent source/lease close, retained-lease accounting, and failure cleanup; verify close-order, rejected-new-lease, leak-reporting, and parser-exception tests.
- [x] 3.3 Add an optional read-only mapped source only if it passes the same bounded lease, byte-order, and cleanup contract as positioned reads; otherwise retain positioned reads as the supported source and verify no raw-address or writable native-file API is reachable from format code.

## 4. Header inspection and reporting

- [x] 4.1 Implement two-phase page-zero validation for platform, file length, magic, version, confirmed geometry, database identity, and confirmed version-47 header fields before decoding referenced ranges; verify valid fixtures report fixture values while corrupt magic, version 48, bad geometry, and invalid ranges fail deterministically.
- [x] 4.2 Represent payloads outside F0 as validated bounded opaque ranges and keep catalog, metadata, table, codec, index, WAL, shadow, recovery, and write contracts as placeholders; verify no F0 path constructs those later-stage objects or fabricates decoded payload types.
- [x] 4.3 Implement the standalone format inspector's structured result plus deterministic JSON and human renderers; verify repeated inspection has stable JSON field order and values, reports opaque ranges correctly, and does not initialize query execution, replay/recovery, or modify a fixture.

## 5. Compatibility integration

- [x] 5.1 Add focused Gradle tests that compare primitive and header results with every version-47 golden fixture and run the inspector against clean read-only fixture copies; verify the copies' hashes are unchanged after successful and failed inspection.
- [x] 5.2 Add a short seeded, timeout-bounded corruption test over truncation and declared lengths with resource limits; verify all generated malformed inputs either decode within their declared bounds or fail through the stable format diagnostic without leaks.
- [x] 5.3 Run the affected module test suites, fixture manifest check, architecture/support-registry checks, and `git diff --check`; verify the reported support matrix claims F0 only and no F1, W0, index, or query-read capability.

## Workflow follow-up

- Archive the change after implementation, review, and verification requirements are satisfied.
- Verify the archived result against the approved proposal, specification, design, and task list.
