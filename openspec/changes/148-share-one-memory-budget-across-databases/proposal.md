# Proposal

Status: draft stub split from change 015 on 2026-12-25.

## Why

Every open database owns its own `MemoryManager` budget. Several databases in one process (Spark
executors, small containers) can together exceed the process's memory. Change 40 left a
process-level budget to "a later change", and the Python package's heap = limit / 4 split is
unmeasured.

## What Changes

- An optional process-level budget that several databases draw from, under the one-manager rule.
- A measurement of the heap / off-heap split before it changes.

## Capabilities

### Modified Capabilities
- `common/memory`, `python/embedding`.
