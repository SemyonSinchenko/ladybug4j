# Tasks

## 1. Measure

- [ ] 1.1 Add per-component byte counters to the aggregate profile. For the `b02` shape on temporal `small` and for a single-INT64 distinct over 10 M distinct values, record in design.md the bytes per entry for keys, hash, link, directory, growth slack, and duplicates across worker resets.

## 2. Fix

- [ ] 2.1 Change the dominant components found in 1.1, keeping the Arrow-shaped state and bounded pre-aggregation. Verify that the worker, partition, and reset sweeps still return equal multisets.
- [ ] 2.2 Add an allocation test that pins bytes per distinct entry on a seeded input with a 32-byte key, at most the bound of the spec delta.

## 3. Verification

- [ ] 3.1 Run `b02_fan_in_window_ctl` on temporal `medium`, one run, for correctness. Verify that the result equals native's and record the aggregate's high-water mark.
- [ ] 3.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json`.

## 4. Archive

- [ ] 4.1 Archive with `/openspec-archive-change`. The maintainer commits from the host.

## Stale requirements (mandatory)

- [ ] S.1 Before archiving, search all main specs (`openspec/specs/**`), `openspec/README.md` and the Javadoc of the touched classes for requirements or text this change makes stale or contradicts. Update every stale requirement through a MODIFIED or REMOVED delta in this change, and list non-spec hits for the maintainer. Archiving with a known stale requirement left in the main specs is not allowed.
