## 1. Attribution

- [x] 1.1 Count spillable arenas by scope name and size on a scratch build (`attribution-040` 4 GiB spilling-on cells);
  survey how each `markSpillable` site returns its bytes (design Context).

## 2. Run scopes (measured, removed)

- [x] 2.1 Prototype: `MemoryScope.markSpillableRun`, `SpillGroup`, run members in `MemoryOwner`, hash-table partition
  run scopes, accumulate and sort run scopes (design D1-D3); tests `SpillRunScopeTest` and a one-arena hash-table run
  spill test.
- [x] 2.2 Measure with `attribution-040` against the 041 tree (design Measurements): gate not met; remove the
  prototype and its tests (design D5); AGENTS.md's rule list unchanged.

## 3. Kept fixes

- [x] 3.1 A closing scope removes itself from its parent's children (design D4);
  `MemoryScopeTest.closedChildrenLeaveTheirParentAndTheRestStillCloseWithIt`.
- [x] 3.2 The in-memory spilling harness keeps the query's failure primary over its spill-files assertion.

## 4. Gate and records

- [x] 4.1 Draft stub 067 (attribute the cost of spilling on when nothing spills), listed in the roadmap.
- [x] 4.2 Spec delta: closed child scopes leave their parent (ADDED, common/memory).
- [ ] 4.3 Regenerate `support-matrix.json` and `build-manifest.json`; run `checkFormat`, `check` and `slowCheck`.
