# Design

## Context

This stage supplies the format boundary below catalog, column, CSR, index, and
WAL readers. The only compatibility target is the normal non-`DESER_DEBUG`
little-endian LP64 representation written by Ladybug `v0.21.1`, storage version
47. Existing research material that describes later storage versions is not an
input to decoding decisions. See `proposal.md` for the motivation and the
format/native-v47 delta for observable behavior.

The established Java architecture assigns native encodings to a dedicated
compatibility area and requires explicit support metadata, bounded native
access, read-only operation, and deterministic unsupported behavior. The
format foundation must therefore avoid pulling in Arrow execution, catalog
objects, or query startup.

## Goals / Non-Goals

**Goals:**

- Establish byte-exact, fixture-backed primitive and page-zero decoding for the
  version-47 target.
- Give later storage readers a bounded page access contract with explicit
  ownership and close behavior.
- Make provenance, native parameters, expected offsets, and fixture hashes
  reviewable alongside the tests that use them.
- Provide a small standalone inspector suitable for F0 diagnostics.

**Non-Goals:**

- Decoding catalog/table metadata, columns, codecs, indexes, CSR, WAL, or
  shadow files.
- Native recovery, write/checkpoint behavior, or accepting adjacent storage
  versions.
- Treating a newer specification or an unverified C++ layout as a fallback.
- Adding Arrow-vector execution or query execution to the format reader.

## Decisions

### Evidence-first format ledger

Each implemented field and primitive codec will have a format ledger entry that
records the `v0.21.1` source path and revision, fixture name and byte offsets,
ABI assumptions, and the test that establishes it. The fixture manifest records
the released-or-built oracle binary URL/SHA-256, generator command, compiler
and platform details, geometry, checksum mode, and fixture hashes. A field is
not decoded solely because it appears in newer prose or a later source tree.

The alternative of transcribing the existing WAL/format research documents was
rejected because they target a newer native format and could silently accept
version-48 layouts.

### Layered bounded reader and checked arithmetic

The common compatibility code will expose a bounded cursor over an explicitly
sized byte region. Primitive decoding consumes only from that cursor and checks
remaining bytes, declared lengths, enum/tag membership, UTF-8 requirements,
and every addition or multiplication before addressing or allocating. Container
decoders receive explicit element and allocation limits derived from the input
region and configured inspection limits.

Page addressing is separate from primitive decoding: validated page geometry
and a validated `PageRange` produce a checked bounded byte range before any
header or payload reader sees it. There is no implicit alignment adjustment and
no raw-address or unbounded memory view.

A single general deserializer with a mode that zero-fills missing fields was
rejected: that native WAL compatibility behavior is not a safe rule for hostile
version-47 database input and would obscure truncation errors.

### Read-only source, leases, and fail-closed cleanup

A storage page source will expose only read-only bounded page/range leases. The
source owns the underlying channel or mapping; each retained range lease is the
authority for its bounded view and is closed exactly once. Source close rejects
new leases and defers physical release until existing retained leases close.
All parse and inspector failure paths close untransferred leases. A portable
positioned-read implementation is the correctness baseline; mapping is an
optional read-only implementation only after it demonstrates equivalent
bounds, byte order, lifetime, and cleanup behavior.

This separates physical file lifetime from decoded values and prevents later
stages from retaining an unbounded or closed mapped view. Eagerly copying the
whole database was rejected because it hides range validation, defeats large
file inspection, and adds unnecessary allocation.

### Two-phase header validation with opaque payload boundaries

Inspection first validates platform assumptions, file length, page-zero bounds,
magic, storage version, and confirmed geometry. Only then does it decode
fixture- and source-confirmed version-47 header fields and validate every
referenced range against the source bounds. Content beyond this stage's
confirmed structures is represented as a bounded opaque range, never as a
speculative catalog or table object.

This two-phase approach makes invalid geometry fail before offset formation.
A permissive parser that returns partial headers was rejected because downstream
storage stages could mistake an unvalidated range for trusted metadata.

### Stable diagnostics and inspector surface

Format failures will use the stage-02 stable unsupported or invalid-format
diagnostic conventions and distinguish unsupported platform/version from
malformed bounded input without embedding host paths or raw payload content.
The inspector produces a structured report model, rendered by separate JSON and
human presenters in deterministic field order. It reports compatibility level,
validated identity/version/geometry/ranges, manifest identity, and opaque
ranges; it does not open the database through the query engine.

Using display strings as the inspector's primary data model was rejected because
it would make JSON stability and fixture comparison dependent on presentation
formatting.

### Fixture-first validation and bounded negative testing

Fixture tooling creates smallest-possible native fixtures for each primitive and
header condition, along with deliberate magic, version, range, truncation, and
overflow corruptions. Java tests compare decoded values and re-encoded supported
primitive bytes to those golden artifacts. A short seeded truncation/declared-
length fuzz test exercises every prefix and selected oversized values under
explicit time and allocation bounds; broader fuzzing remains an external,
opt-in workload.

Pure unit tests built from manually authored Java byte arrays were rejected as
the acceptance oracle because they cannot establish native layout fidelity.

## Risks / Trade-offs

- [The local native checkout is not proven to be the pinned tag] → Fixture
  setup verifies the exact `v0.21.1` source revision or released binary version
  before generating or accepting fixtures, and records that identity.
- [Native layout differs across compiler ABI or debug configuration] → The
  manifest pins normal non-`DESER_DEBUG` little-endian LP64 assumptions and
  tests reject any incompatible recorded environment.
- [Large malicious lengths cause allocation or offset overflow] → Container
  limits, checked arithmetic, and bounded source ranges are applied before
  allocation or addressing.
- [Mapped buffers outlive file ownership] → Leases govern every exposed range;
  positioned reads remain available as the reference implementation.
- [Later-stage features pressure this reader to infer payload types] → The
  opaque-range boundary and support metadata require a later approved stage to
  introduce each decoder.

## Migration Plan

No on-disk migration exists. This is a read-only capability: deploy it behind
F0 inspection support, retain no durable Ladybug4j format, and roll back by
removing the Java implementation. Native files are never modified during
rollout, inspection, or rollback.
