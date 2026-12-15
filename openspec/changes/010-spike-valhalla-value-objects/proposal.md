# Proposal

Depends on: 009-fuse-decode-word-at-a-time.

Status: scheduled on 2026-12-15 (maintainer) as the first of three memory-model changes (010, 011, 012), before
the public API and the SPIs: its findings decide what the join-entry layout of 012 and the state 011 must spill may
be made of. Deferred since the 2026-10-31 replan until then.

Added question for 011 and 012 (2026-12-15): value objects (flattened arrays of value records) against the
off-heap primitive struct-of-arrays layouts of `AGENTS.md` for data-sized state, measured on a join-entry shape
(hash, next link, internal-ID keys together; 012) and an aggregate-entry shape, chain walks of 1-16 entries, with
the allocation, GC marking and spill (Arrow IPC from the same buffers, `AGENTS.md` spilling rules) consequences of
each.

## Why

Valhalla value classes (JEP 401) are not part of JDK 25. They were integrated into
OpenJDK mainline in July 2026, targeting JDK 28 as a preview feature, and the next LTS
is expected to still treat them as preview. We should know where they would matter
before they stabilize, without adopting a preview feature in the main build.

## What Changes

- A throwaway branch on a JDK 28 early-access build with `--enable-preview`. The main
  build stays on JDK 25.
- Measure the candidates with the change 27 harness: time/op, allocation/op, GC, and
  JFR allocation samples.
  - Plan-time records in optimizer enumeration.
  - Values at the client/API boundary. Erased generics still box, so record the
    measured limit.
  - Remaining small heap structs in per-batch shells.
  - Vector API behavior in cold queries (C1/interpreter) under a Valhalla build.
- A findings record in this change's `design.md`: change size, measured effect, and an
  adopt-when-LTS recommendation per candidate.

## Non-goals

Merging any `value` class; changing the JDK baseline.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
None.

## Impact

Findings only.
