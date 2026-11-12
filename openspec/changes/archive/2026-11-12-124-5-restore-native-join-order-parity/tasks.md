# Tasks

## 1. Diagnosis

- [x] 1.1 Add a trace option (or reuse the pass trace) that lists every retained subplan of a query graph with its estimate and cost. Capture native's equivalent for q3, q6 and b02 with `liblbug` (`EXPLAIN LOGICAL`, plus native debug output where available). Write in design.md the first step where each diverges and why.

## 2. Fix

- [x] 2.1 Correct the diverging estimation, costing or enumeration step. Verify that the chosen plans of q3, q6 and b02 equal native's join order and build sides.
- [x] 2.2 Add golden optimizer tests over in-memory sources with fixed statistics for the three shapes, asserting native's join order. Record the native captures in the optimizer fixture manifest. Verify that every existing optimizer golden still matches, or record each changed plan with native's plan as evidence.

## 3. Verification

- [x] 3.1 Run LSQB q3 and q6 on LSQB SF1, and b02 on temporal `medium`, with `--query-memory-limit 4g`, one run each, for correctness only. Verify that results equal native's and the high-water mark stays below 4 GiB.
- [x] 3.2 Run the 30 LDBC queries at SF0.1 through `make ldbc-compatibility`. Verify that every result still matches.
- [x] 3.3 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json`.

## 4. Archive

- [x] 4.1 Archive with `/openspec-archive-change`. The maintainer commits from the host.

## Stale requirements (mandatory)

- [x] S.1 Before archiving, search all main specs (`openspec/specs/**`), `openspec/README.md` and the Javadoc of the touched classes for requirements or text this change makes stale or contradicts. Update every stale requirement through a MODIFIED or REMOVED delta in this change, and list non-spec hits for the maintainer. Archiving with a known stale requirement left in the main specs is not allowed.
