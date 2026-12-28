# Proposal: Keep generated stages across processes

Status: draft stub from the maintainer's request of 2026-12-28, a follow-up to draft
`411-make-hybrid-execution-the-default`. Scope to be designed.

## Why

In a hybrid engine, a short query runs interpreted because compilation finishes too late
(InkFuse, section V-B; Ladybug4j's adaptive mode behaves the same way). In Ladybug4j the cost is
JVM-specific:

- generating and defining the class;
- the C1 and C2 tier-up of the new class, about 50-140 ms of JIT time (decision of 151.2);
- a stage cache that lives only as long as the database process.

So every new process pays again for the same canonical stage keys. Cold start is already a gap:
on SF0.1 the first execution took 1,869 ms against native's 114 ms, and 1,139 ms with the JDK AOT
cache (`openspec/history/measurements.md`). Draft 406 ships an AOT cache for the engine's own
classes. Generated stage classes are not part of it.

## What Changes

- Candidate: write each generated stage's class bytes, under its canonical cache key (which
  already includes every semantic and configuration input), to a bounded directory next to the
  spill directory. Never write them into a database directory. A later process defines the class
  from disk instead of emitting it.
- Validate the key, the emitter version and the class-file checksum before use. On any mismatch,
  discard the entry and compile as usual. A corrupt or stale entry must never change a result.
- Measure whether loading from disk recovers enough of the latency. Tier-up still happens per
  process. Also measure whether the JDK AOT cache from draft 406 can profile generated classes
  defined by a hidden or filtering class loader; if not, record it.
- Pre-warming, decided by measurement: compiling at open time the stages of a recorded workload
  (benchmark harness only).

## Gate

Cold first execution and first-N-executions latency on SF0.1 and SF1 LDBC/LSQB against draft 411
without the persisted cache. The rows must be identical, and a corrupted-entry test must fall back
to compiling.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("Bounded reclaimable cache", "Canonical cache key")

## Impact

`codegen`, `main` (directory option and its lifetime), security review of loading class bytes
from disk (only bytes the engine itself wrote, checked by checksum and key).
