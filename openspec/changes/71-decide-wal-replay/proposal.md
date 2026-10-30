# Proposal

Depends on: 70-add-exists-and-count-subqueries.

## Why

Native Ladybug checkpoints lazily, so real databases often have a pending WAL, and
Ladybug4j refuses to open them today. Read parity for live databases needs in-memory
WAL replay (MVCC visibility, local storage overlays, catalog changes) without
mutating files. This is a large investment, and it needs an explicit decision.

## What Changes

- A decision record in this change's `design.md`:
  - a measured inventory of WAL record kinds produced by typical native workloads at
    `v0.21.1`, using the existing W0 inspector on generated databases;
  - the replay semantics required for each kind;
  - an estimate.
- Options:
  - (a) keep requiring checkpointed databases and improve the refusal diagnostic
    (for example, "run CHECKPOINT in Ladybug");
  - (b) schedule WAL replay as a sequence of changes.

  The maintainer decides. If (b), the follow-up changes are added to the order table.
- No replay code.

## Non-goals

Implementing replay.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
None.

## Impact

Decision only.
