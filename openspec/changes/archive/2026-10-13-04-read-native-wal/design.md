# Design

## Context

Stage 03 provides strict little-endian primitive decoding, checked ranges, read-only file access, stable format diagnostics, and F0 reporting. Stage 04 adds a separate WAL format boundary in `storage`; it must not depend on the stage-05 execution `ValueVector`, stage-06 catalog objects, or query startup. See `proposal.md` for motivation and `specs/storage/wal-read/spec.md` for behavior.

The pinned `v0.21.1` source differs materially from newer WAL research material. In that tag, the header object contains the database UUID and checksum flag, each record object contains an unsigned 64-bit payload length followed by a one-byte record type and its payload, and an enabled checksum appends one checksum word to each complete object. The checkpoint record has no later-version bundle payload, and records have no later owner trailer. The repository's `ladybug/` worktree is not assumed to be at the pinned revision; evidence must come from the `v0.21.1` Git object or a verified detached worktree.

## Goals / Non-Goals

**Goals:**

- Establish a source- and fixture-backed W0 grammar for active and frozen WAL artifacts.
- Validate checksums, framing, record payload boundaries, and recovery-relevant commit/checkpoint offsets with bounded resources.
- Keep WAL serialized-value models independent of execution memory and catalog types.
- Expose immutable inspection and descriptive replay-plan contracts while preserving side-effect-free replay/recovery placeholders.
- Integrate deterministic `wal inspect` reporting and pending-artifact refusal without creating query execution.

**Non-Goals:**

- Replaying records, applying or parsing shadow pages, completing checkpoints, truncating tails, or writing any durable artifact.
- Decoding later-version owner trailers, named-sequence records, checkpoint bundle fields, or attached-graph rules.
- Constructing catalog entries, storage tables, Arrow buffers, or execution `ValueVector` instances from WAL payloads.
- Treating a structurally valid WAL as proof that its database can be opened or recovered by Ladybug4j.

## Decisions

### Maintain a pinned WAL evidence ledger and generated fixture family

A WAL ledger will record every accepted type code, field order and width, object/checksum boundary, transaction rule, and payload support decision with a `v0.21.1` source path plus one or more fixture references. The fixture manifest will identify the exact tag commit, platform/ABI, released oracle asset URL and SHA-256 where applicable, generator source and command, checksum mode, expected object offsets, transaction outcome, and hashes.

The released `v0.21.1` binary remains the preferred oracle. Because ordinary clean shutdown can retire WAL files and the release CLI cannot necessarily emit every record/torn-tail case, a minimal fixture-only generator or instrumentation may be compiled from a verified detached `v0.21.1` source tree. The manifest will explicitly distinguish release-binary fixtures from compiled instrumentation. Derived corruptions will name their valid parent and deterministic byte edit.

Using the current `ladybug/` worktree or the newer WAL specification as an implicit oracle was rejected because both can include post-tag fields while still producing plausible framing.

### Scan physical objects before decoding semantic payloads

The scanner will open one explicitly selected artifact with read-only options, snapshot its length, and process physical objects in file order. It first reads the fixed header bytes raw to discover the checksum flag, then validates the header object and its optional checksum. Each record is handled as a bounded object containing the length prefix and exactly that many payload bytes, followed by an optional checksum word. Checked unsigned-length conversion and file-range arithmetic occur before any read, copy, or allocation.

A record descriptor preserves physical start/end offsets, payload start/end offsets, framed length, checksum state, and type. Semantic decoding receives only the bounded payload region. Opaque content is represented by offset and length into the inspected read-only artifact; it never becomes an unbounded view and the immutable final report owns no file handle or lease.

Reading the whole WAL into one byte array was rejected because WAL size is not bounded by Java array limits and such a copy obscures physical offsets. Guessing the next frame after malformed input was rejected because bytes beyond a failed boundary are untrusted.

### Port the checksum literally and verify objects in bounded passes

The checksum implementation will mirror the pinned source's unsigned 64-bit operations, little-endian eight-byte words, initial value, multiplication constant, and 0-7 byte remainder hash. Header and record checksums cover exactly the bytes passed between native `onObjectBegin` and `onObjectEnd`; the stored checksum itself is excluded.

Object verification will stream aligned chunks from the bounded range, retaining at most the final seven bytes needed by the remainder algorithm. Semantic decoding may then read the already validated range in a second bounded pass. This favors simple failure ordering and bounded memory over a more complicated one-pass parser/checksummer. Golden vectors cover all remainder widths, enabled and disabled modes, high-bit values, corruption, and truncation at checksum boundaries.

Substituting CRC, a JDK hash, signed-overflow checks, or checksumming only the record payload was rejected because none matches the native algorithm or coverage.

### Use an immutable native-shaped record model with format-only values

`WalRecord` will be a sealed native-shaped model with immutable variants for every type present in `v0.21.1`. Common metadata carries type and byte ranges; variants expose only source- and fixture-established fields. A small `WalRecordVisitor` contract provides exhaustive downstream handling without reflection. Rendering and replay-plan construction consume this model; the scanner itself uses direct type dispatch for clarity.

`SerializedLogicalType` and `SerializedValueVector` live at the format boundary and use stage-03 primitive readers. They contain serialized type identity, cardinality, validity information, decoded supported primitive values, and/or bounded opaque descriptors. They own no Arrow memory, execution vectors, storage leases, or catalog types. Primitive support is explicit; nested, extension, or otherwise unestablished value bodies remain typed opaque ranges after their enclosing frame has been validated.

Reusing the placeholder execution `ValueVector` was rejected because it would invert the stage order, create a second ownership problem, and make WAL inspection depend on runtime semantics. Fully decoding catalog/index/alter payloads was rejected because those types belong to later stages; their validated record body remains opaque unless W0 needs and fixtures establish a leading primitive field.

### Separate physical validity from transaction-tail classification

The scanner maintains the last fully validated record offset and the end offset of the last validated commit. It does not publish a later commit until that complete record, including its checksum when enabled, is valid. A final checkpoint marker is recorded separately and is valid only as the final complete record.

The inspection result classifies the suffix as `CLEAN`, `UNCOMMITTED`, `TORN`, or `CORRUPT`, with the first affected offset and available extent. `UNCOMMITTED` means complete validated records occur after the last commit without a later commit. `TORN` means EOF interrupts a required frame or checksum. `CORRUPT` covers checksum mismatch, impossible length/type, illegal checkpoint placement, or malformed payload. Records beyond the first malformed physical or semantic boundary are not trusted or scanned heuristically.

A `WalReplayPlan` is immutable descriptive metadata: trusted record range, last commit boundary, checkpoint status, and records that native recovery would consider. It has no apply method and owns no file resources. `WalReplayer` remains a placeholder whose callable replay entry fails through the stable unsupported-feature diagnostic before opening a path or consuming a plan.

Silently truncating to the last commit, treating corruption as a clean uncommitted suffix, or exposing a partially decoded transaction as committed was rejected.

### Keep open refusal separate from explicit inspection

A main-layer pending-artifact guard derives the exact active WAL, frozen WAL, and shadow sibling paths used by `v0.21.1`, checks existence without opening or modifying them, and returns a deterministic diagnostic naming all detected artifact classes. Every normal native database-open entry point must invoke it before F0 database inspection, catalog initialization, or query state. Because database/query open remains a later-stage placeholder, this stage adds and tests the guard rather than inventing query execution.

The explicit `wal inspect <artifact> [--json]` route bypasses only the clean-database requirement and opens only the selected WAL read-only. It never follows the database identity to another file and never inspects shadow content.

Automatically replaying, deleting an empty WAL, or allowing open after only a framing check was rejected because W0 is not recovery.

### Reuse structured reports and keep rendering at the tools boundary

The storage scanner returns an immutable `WalInspectionReport` containing qualified compatibility claims, header/checksum data, ordered record descriptors, payload support, last commit, checkpoint status, suffix classification, and stable diagnostics. The tools module renders fixed-order JSON and human text. The launcher adds the unambiguous `wal inspect` command while retaining the existing F0 database inspector command.

The support registry changes the WAL read/inspector scope to W0 while keeping replay, checkpoint application, shadow handling, and writes as placeholders. Generated support and build manifests are regenerated from code rather than edited by hand.

Serializing display strings from storage was rejected because it couples the scanner to CLI formatting and makes stable machine output difficult to test.

### Enforce read-only behavior structurally and with mutation probes

Production WAL code will use only read-only open options and positioned reads. It will have no reachable truncate, delete, move, write, force/sync, or writable-map operation. Tests inspect copies surrounded by database, active WAL, frozen WAL, shadow, and sentinel files, then compare hashes, sizes, names, and directory listings after successful and failing scans. Placeholder tests install access probes and verify failure precedes file access.

Relying only on documentation or checking one successful fixture was rejected because native recovery code commonly mutates tails and checkpoint artifacts on failure paths.

## Risks / Trade-offs

- [The current native checkout is not at `v0.21.1`] → Read evidence through the pinned Git object or verified detached worktree and record the exact commit in the ledger and manifest.
- [Large record payloads exceed heap or Java array bounds] → Stream framing/checksum work over long bounded ranges, cap only materialized strings/value collections before allocation, and preserve unsupported bodies as offset/length descriptors.
- [Opaque payloads hide a malformed nested value] → Only payload families whose outer grammar is fixture-established may be opaque; the ledger states the validation depth and support status, and no semantic claim is made beyond that boundary.
- [Checksum-disabled torn bytes accidentally resemble a valid frame] → Apply exact framing/type/payload validation, report the first failure, and never scan for a later resynchronization point.
- [A two-pass object scan costs additional I/O] → Prefer correctness and bounded memory for offline inspection; measure representative small fixtures before considering a fused pass.
- [Pending-artifact checks race with external writers] → W0 is an offline/read-only diagnostic, not a recovery lock protocol; document the requirement for quiescent artifacts and never mutate in response to a race.
- [The visitor and record variants become boilerplate] → Keep one sealed hierarchy and one exhaustive visitor only; do not add factories, mutable DTO mirrors, or a second payload hierarchy.

## Migration Plan

There is no on-disk migration. Introduce the scanner and CLI as additive read-only paths, update support metadata from placeholder to the exact W0 subset only after fixture and mutation tests pass, and retain all recovery/write statuses as placeholders. Rollback removes the W0 path and restores its support status; native files require no cleanup because no stage-04 operation changes them.
