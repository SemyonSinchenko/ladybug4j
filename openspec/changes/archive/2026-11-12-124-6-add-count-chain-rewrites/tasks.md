# Tasks

## 1. Native facts

- [x] 1.1 Read native `v0.22.1` `CountRelTableOptimizer`, the count extend chain, and the count anti-edge chain operators. Record their exact match conditions, direction and multiplicity handling, and null and empty semantics in design.md, with source citations. Capture native `EXPLAIN` for LSQB q1 and q9 and two negative shapes.

## 2. Extend chain

- [x] 2.1 Implement the rewrite and the operator: per-hop count vectors leased from the memory manager, overflow-checked counts, and morsels split by source offsets. Add unit tests over in-memory graphs with hand counts (multi-edges, self-loops, an empty hop, a hop to a different table) and the negative shapes.
- [x] 2.2 Add an allocation-budget test: no per-edge heap allocation, count vectors reused across hops within an execution, and every execution of a prepared statement leasing the same native owners and releasing all of them (design D9).

## 3. Anti-edge chain

- [x] 3.1 Implement the rewrite and the operator for the q9 shape. Update the scenario "Anti-edge chain stays a mark join" to the rewritten plan. Add hand-counted unit tests, including graphs where the negated edge exists in both directions.

## 4. Verification

- [x] 4.1 Run LSQB q1 and q9 on LSQB SF1, one run each, for correctness. Verify that counts equal native's captures.
- [x] 4.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json`, and confirm that only the two operator entries changed status.

## 5. Archive

- [x] 5.1 Archive with `/openspec-archive-change`. The maintainer commits from the host.

## Stale requirements (mandatory)

- [x] S.1 Before archiving, search all main specs (`openspec/specs/**`), `openspec/README.md` and the Javadoc of the touched classes for requirements or text this change makes stale or contradicts. Update every stale requirement through a MODIFIED or REMOVED delta in this change, and list non-spec hits for the maintainer. Archiving with a known stale requirement left in the main specs is not allowed.
