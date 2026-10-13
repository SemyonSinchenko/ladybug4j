# Tasks

## 1. Native evidence and fixture corpus

- [x] 1.1 Verify the exact Ladybug `v0.21.1` commit and released Linux x86-64 oracle asset, then add a WAL format ledger covering header fields, active/frozen/shadow path suffixes, object and checksum boundaries, record type codes, payload field order, transaction/commit behavior, and the payload validation depth; verify a ledger test rejects missing pinned-source or fixture references.
- [x] 1.2 Add reproducible fixture-only generation from the released oracle where possible and explicitly documented pinned-source instrumentation where necessary, producing checksum-enabled and checksum-disabled fixtures for every `v0.21.1` record type plus supported primitive and typed-opaque serialized values; verify expected header, frame, payload, and checksum offsets against native output.
- [x] 1.3 Add committed, multi-transaction, complete-uncommitted, torn-header, torn-frame, torn-checksum, final-checkpoint, non-final-checkpoint, unknown-type, impossible-length, malformed-payload, and corrupt-checksum fixtures, deriving corruptions from named valid parents; verify each expected commit/tail outcome with the pinned oracle or recorded native recovery boundary.
- [x] 1.4 Publish and validate the WAL fixture manifest with tag commit, oracle URL/SHA-256 or instrumented-build provenance, platform/ABI, generator commands, checksum modes, expected boundaries/statuses, and artifact hashes; verify the checker fails for a changed hash or any missing record type, checksum remainder, value-support class, or tail class.

## 2. Bounded WAL input and native checksums

- [x] 2.1 Implement read-only long-offset WAL input and checked range arithmetic over a snapshotted file length, reusing stage-03 primitive semantics without reading the whole artifact; verify focused tests cover empty files, unaligned fields, long-range overflow, EOF at every fixed-field byte, and rejection before out-of-range access or allocation.
- [x] 2.2 Port the pinned native checksum algorithm with explicit unsigned 64-bit wraparound, little-endian words, and the exact remainder hash; verify golden tests match native results for remainders 0 through 7, high-bit inputs, multi-chunk ranges, and deterministic single-byte corruption.
- [x] 2.3 Implement header discovery and validation for database identity, checksum mode, optional stored checksum, and exact physical offsets; verify enabled/disabled golden headers pass while torn, invalid-flag, mismatched-checksum, and later-layout inputs produce stable diagnostics without trusting following bytes.
- [x] 2.4 Implement bounded record-frame scanning for the unsigned length prefix, payload range, optional checksum, and physical/payload offsets; verify every truncation prefix, impossible unsigned length, unknown type, checksum mismatch, and trailing invalid bytes stops at the first untrusted boundary with bounded memory.

## 3. WAL records and serialized values

- [x] 3.1 Add stable explicit `v0.21.1` record-type encodings, the immutable sealed `WalRecord` variants, common byte-range metadata, and one exhaustive `WalRecordVisitor`; verify enum declaration order cannot change native codes and visitor coverage includes every fixture-backed record type without reflection or mutable DTO mirrors.
- [x] 3.2 Implement format-only `SerializedLogicalType` and `SerializedValueVector` models with explicit validity/cardinality, supported primitive decoding, and typed bounded opaque descriptors for valid unsupported bodies; verify supported values match native fixtures and unsupported/nested/extension values neither guess content nor construct or depend on execution `ValueVector`, Arrow, or catalog types.
- [x] 3.3 Implement payload decoders for transaction control and every fixture-established fixed primitive field, including table, column, row, offset, direction, sequence, and record-specific counts; verify one golden fixture per native record type reports the expected fields and exact residual opaque ranges.
- [x] 3.4 Register precise implemented/partial support and stable malformed/unsupported diagnostics for framing, record payloads, and serialized values; verify architecture and support-registry tests reject later-stage dependencies, duplicate entries, unregistered public contracts, and claims beyond the fixture-backed W0 subset.

## 4. Transaction inspection and replay boundaries

- [x] 4.1 Implement commit tracking that advances only after a complete validated commit object and produces immutable replay-plan metadata for the trusted range; verify empty, one-transaction, multi-transaction, and complete-uncommitted fixtures report the native last-commit offset and never include an uncommitted suffix in the trusted replay range.
- [x] 4.2 Implement `CLEAN`, `UNCOMMITTED`, `TORN`, and `CORRUPT` suffix classification with first-affected offset and available extent; verify torn and corrupt fixtures preserve the earlier commit boundary, stop at the first failed object, and never resynchronize into later bytes.
- [x] 4.3 Implement v0.21.1 final-checkpoint classification with no bundle payload or owner trailer; verify a final marker is reported separately, a marker followed by another record is corrupt, and later-version checkpoint/owner fields are rejected rather than decoded.
- [x] 4.4 Replace the stage-02 WAL replay placeholder surface cleanly with the native-shaped `WalReplayer` contract while retaining replay, shadow parsing/application, checkpoint cleanup, and durable mutation as placeholders; verify each callable placeholder raises its stable unsupported-feature error before opening a path, consuming a plan, allocating a durable ID, or changing any artifact.

## 5. Read-only inspection and pending-artifact refusal

- [x] 5.1 Implement `WalInspector` and its immutable report over the bounded scanner, including W0/F0 qualification, header/checksum state, ordered record descriptors, payload support, commit boundary, checkpoint status, suffix classification, and stable diagnostics; verify reports own no file handle, lease, raw buffer view, or mutable list after inspection closes.
- [x] 5.2 Add a main-layer guard for the exact v0.21.1 active WAL, frozen WAL, and shadow sibling paths and require normal native database-open boundaries to invoke it before format/catalog/query initialization; verify each artifact alone and in combination produces a deterministic non-recovery diagnostic while clean paths proceed to the existing next boundary.
- [x] 5.3 Add read-only architecture and mutation-probe tests around successful, uncommitted, torn, and corrupt inspection plus all refusal/placeholder paths; verify database, WAL, frozen WAL, shadow, and sentinel hashes, sizes, names, and directory listings remain identical and no write, truncate, rename, delete, force/sync, or writable-map API is reachable.

## 6. CLI, compatibility metadata, and integration

- [x] 6.1 Add `wal inspect <artifact> [--json]` routing without changing the existing F0 database inspector command; verify usage errors and valid, uncommitted, torn, corrupt, checksum-enabled, and checksum-disabled fixtures produce deterministic exit codes and stable human/JSON output without initializing query execution.
- [x] 6.2 Update support metadata so WAL reading and the inspector advertise only the fixture-backed W0 subset while replay, recovery, shadow handling, checkpoints, writes, F1, indexes, and queries remain explicitly unsupported; regenerate `support-matrix.json` and `build-manifest.json` and verify generated claims agree with callable behavior.
- [x] 6.3 Run focused common checksum/serialization tests, storage WAL tests, main refusal tests, tools CLI tests, fixture-manifest verification, architecture/support-registry checks, and `openspec validate 04-read-native-wal --strict`, all under finite timeouts; then run `git diff --check` and verify `git status --porcelain` contains no untracked stage-04 implementation, fixture, manifest, or specification files.

## Workflow follow-up

- Archive the change after implementation, review, and verification requirements are satisfied.
- Verify the archived result against the approved proposal, specification, design, and task list.
