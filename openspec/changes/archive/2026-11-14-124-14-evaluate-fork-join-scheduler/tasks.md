# Tasks

## 1. Variant (D1-D3)

- [x] 1.1 Implement the `ForkJoinPool` variant behind `TaskScheduler` with fixed parallelism and no compensation threads; add the `ExecutionOptions` seam.
- [x] 1.2 Parameterize the scheduler, task, streaming, iterative, saturation, shutdown, cancellation and interrupt tests over both implementations; check allocation budgets for both.
- [x] 1.3 Add `scheduler.forkJoin` to the runner allowlist with tests.

## 2. Gate (D4, at most 60 minutes on AWS)

- [x] 2.1 Add profile `gate-124-14` to `checkpoint2.py`; dry-run it on the laptop.
- [x] 2.2 Run `checkFormat`, `check` and `git diff --check`; run the gate on one instance from the maintainer; record the result and the decision in design.md.

## 3. Decision (D5)

- [x] 3.1 Remove the losing implementation, the seam and, if the executor stays, the allowlist entry; reduce the spec delta to the outcome; rerun the scheduler tests.

## 4. Archive

- [x] 4.1 Regenerate `support-matrix.json` and `build-manifest.json`; archive with the delta synced. The maintainer commits from the host.
