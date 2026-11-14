# Tasks

## 1. Laptop attribution

- [ ] 1.1 Pick M (D2) and candidate S values (D3) from laptop attribution runs of LDBC SF0.1 (no timing evidence kept); record them in design.md.

## 2. Scheduler paths

- [ ] 2.1 Run one-worker dependency pipelines on the coordinator (D1) with the exclusions; tests for results, first error, cancellation, deadline, caller interrupt, and cleanup.
- [ ] 2.2 Resolve worker counts from exact morsel counts (D2); tests for small, large and count-less sources.
- [ ] 2.3 Add the bounded spin before park to the coordinator and hand-off waits (D3); tests that every wait keeps its timeout.
- [ ] 2.4 Run the saturation, shutdown and iterative-pipeline tests unchanged; fix any regression.

## 3. Gate (D4, at most 60 minutes on AWS)

- [ ] 3.1 Add profile `gate-124-13` (with idle-state record and restore) to `checkpoint2.py`; dry-run it on the laptop.
- [ ] 3.2 Run `checkFormat`, `check` and `git diff --check`; run the gate on one instance from the maintainer; set S and M from it; record the result in design.md.

## 4. Archive

- [ ] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced. The maintainer commits from the host.
