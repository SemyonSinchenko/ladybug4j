# Spec Delta

## MODIFIED Requirements

### Requirement: In-place selection writer
A chunk's batch state SHALL provide a selection writer over reusable state-owned scratch. A writer SHALL begin an `INDEXED` or `BITMASK` selection with a capacity checked against the row domain, and expose a writable bounded segment. An untrusted writer SHALL publish only after validating ordering, uniqueness, and domain bounds. A writer filled by a generated loop that writes strictly ascending in-domain positions by construction MAY publish its count without per-position validation, except in the checked lifetime mode, where it SHALL validate. Reuse MUST NOT allocate native memory, an arena, or a heap array.

#### Scenario: Refine the current selection
- **WHEN** a filter reads the chunk's current selection, of any form, and writes the surviving positions through the writer
- **THEN** the published selection contains exactly the survivors in ascending order and the prior selection was readable until publication

#### Scenario: Invalid written positions
- **WHEN** written positions are descending, duplicated, negative, or outside the row domain, or the written count exceeds the begun capacity
- **THEN** publication fails, the previously published selection remains installed, and no consumer observes the invalid positions

#### Scenario: Bitmask tail bits
- **WHEN** a bitmask is written with bits set beyond the row domain
- **THEN** publication clears every out-of-domain bit before computing the selected count, so whole-word vector writes need no tail masking and no consumer observes those bits

#### Scenario: Steady-state reuse
- **WHEN** a writer refines selections across many batches of the same chunk
- **THEN** no native allocation, arena creation, governor call, or heap array allocation occurs after the first batch

#### Scenario: Trusted publication
- **WHEN** a generated filter loop publishes its survivors through the trusted path
- **THEN** no per-position validation runs, the published selection equals the validated publication's, and in the checked lifetime mode the same publication is validated

## ADDED Requirements

### Requirement: Native segments on hot paths
Vector, selection, and stage views SHALL expose only native memory segments, including for zero-length buffers, so a kernel call site never sees a heap segment. Heap segments SHALL appear in main sources only at documented API and test boundaries.

#### Scenario: Empty views are native
- **WHEN** an empty vector, an empty selection, and an empty stage frame expose their segments
- **THEN** every segment is a native segment of length zero

#### Scenario: No heap segment in main sources
- **WHEN** the architecture test scans main sources
- **THEN** `MemorySegment.ofArray` appears only in the documented boundary helpers
