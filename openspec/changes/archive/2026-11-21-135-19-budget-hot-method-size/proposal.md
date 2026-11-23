# Proposal

Depends on: 135-18-read-kernel-operands-outside-definitions (its predecessor in the order; it rewrites the
same loops); 135-6-stabilize-jit-steady-states. Added by the maintainer on 2026-11-20.

## Why

AGENTS.md ("Generated code safety") budgets the size of generated methods only. Handwritten hot methods
have no budget, and their size has cost measured time more than once:
- OSR versions of `HashTable$WorkerPartitions.appendEntries` reached 70-94 KB and the hot operators never
  got a C2 version of their own; with OSR off the pooled medians fell 35-36 % (change 135 checkpoint,
  "Where the time goes" item 2; change 135.6);
- one 2,500-bytecode method with ten loops made `ts-group` 2.4x slower (change 135.13);
- an inlined check chain broke C1 in 25 of 96 unpack routines (change 124.11).

## What Changes

- **Rule:** a handwritten hot method (operators, storage decode, hash table, aggregate and sort loops) has
  at most one hot loop, or one loop per type and flavor in split methods; it stays within a bytecode
  budget recorded next to the check (initial value from the current hot methods, so the check starts
  green after the splits this change makes).
- **Check:** an architecture test reads the bytecode size of the methods in a named list of hot classes
  (from the class files, no agent) and fails above the budget; adding a hot class adds it to the list.
- **Splits:** the methods above the budget today are split per loop and type, measured with the existing
  JMH cases (GC profiler) and kept only without a regression.
- **AGENTS.md:** the maintainer adds the rule to "Loop shape the JIT can optimize" (AGENTS.md is maintainer
  text; this change proposes the sentence in its design).

## Non-goals

JVM flags (change 135.6 decided against them); generated-method budgets (unchanged).

## Capabilities

### Modified Capabilities
- `architecture/ladybug-contracts`: a hot-method size requirement.

## Impact

`processor`, `storage`, `common`; architecture tests.
