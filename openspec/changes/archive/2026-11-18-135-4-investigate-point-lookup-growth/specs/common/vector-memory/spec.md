# Spec Delta

## MODIFIED Requirements

### Requirement: Region exclusions and cap
Buffers that outlive the execution, buffers at or above a size threshold, buffers that replace a grown buffer and reach the growth threshold of half a region chunk, spillable state, allocations whose new region chunk does not fit the query's limit, and every allocation made after the execution's closed-but-unreleased bytes reach a cap SHALL use an owner arena, not the execution region. The first allocation of a buffer that starts empty SHALL NOT count as growth. Each such allocation SHALL be counted by reason. Client results and Arrow exports SHALL NOT be region members.

#### Scenario: Cap bounds pinned memory
- **WHEN** an execution repeatedly allocates and closes transient buffers until its closed-but-unreleased bytes reach the cap
- **THEN** later allocations use owner arenas, their bytes are released at once when closed, the closed-but-unreleased high-water stays at most the cap plus one chunk, and the fallback is counted with the cap reason

#### Scenario: Large and growing buffers stay outside
- **WHEN** an execution allocates a buffer above the size threshold and grows another buffer to at least the growth threshold
- **THEN** both use owner arenas, counted with the size and growth reasons, and their replaced or closed bytes are released at once

#### Scenario: Small growth stays in the region
- **WHEN** an execution grows a buffer to less than the growth threshold, or writes the first bytes into an empty UTF-8 data region
- **THEN** the new buffer is a region member, no fallback is counted, and the replaced bytes stay reserved until the execution ends

#### Scenario: A chunk over the limit falls back
- **WHEN** a query's remaining limit admits a small allocation but not a new region chunk
- **THEN** the allocation succeeds as an owner with an arena of its own, counted with the limit reason, as it would with one arena per owner

#### Scenario: Region member cannot be exported
- **WHEN** code attempts to export or transfer an execution-region member to a client result
- **THEN** the attempt fails deterministically before any export structure is created

## ADDED Requirements

### Requirement: Shared-arena closes per execution bounded by plan and morsels
The number of shared arenas an execution creates and closes SHALL be bounded by a plan-shaped part plus a bounded number per morsel claimed; it SHALL NOT grow with the pages, segments or rows read within a morsel.

#### Scenario: One-row lookup at two scales
- **WHEN** the same primary-key lookup with string outputs, with or without one hop, returns one row over a database and over one more than ten times larger, in the default execution-region mode
- **THEN** each execution closes exactly one shared arena, its execution region's, at both scales
