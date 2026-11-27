# Tasks

## 1. Harness additions (design D3)

- [x] 1.1 Process start-to-ready timing in both runners: launcher spawn-to-exit, worker process start to `Database.open`, native interpreter and library start to open; fields in the cold record; tests.
- [x] 1.2 Cold first-batch time in the cold record; test.
- [x] 1.3 `--drop-page-cache` in both runners (sync, drop caches before each fork; refuse up front without privilege); tests for the refusal path.
- [x] 1.4 `--cold-repeats n` and `--series n` in both runners; tests.
- [x] 1.5 LDBC SF10: manifest pin (size, SHA-256), `datasets.py ldbc --scale 10`, build time and database size in the build record; offline-check updates; test of the pin refusal.
- [x] 1.6 Sparse and AML class A queries with controls, pinned, with native results at `tiny` and planned shares recorded; offline check.
- [x] 1.7 Campaign profiles `campaign150-a` … `-d` (`benchmark/harness/remote/campaign150.py`) on the existing remote kit (`checkpoint4.py`/`session.py` phase framework: per-phase budgets, drops, calibration, idle states, `DONE`), the image driver cells of Q2, and the analysis report with a test on a recorded sample.
- [x] 1.8 `timeout 120s openspec validate 150-0-plan-measurement-campaign --strict`, `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 2700s ./gradlew check --no-daemon`.

## 2. AOT spike (design D4, host A)

- [x] 2.1 GraalVM Community for JDK 25 on host A; native-image of the benchmark worker, interpreted only, in a scratch copy of the tree; record each blocker and what it needed; time-box about 4 hours.

## 3. Campaign (design D1, D2)

- [x] 3.1 Run roles A–D, starting hosts only when queued and stopping each only after `DONE` with no java process left; report every start and stop.
- [x] 3.2 Analyse; fill design "Results" per question, with exact scope and noise labels; follow-up drafts for findings.

## Workflow follow-up

- The maintainer commits from the host.
- Archive the change and sync the two deltas.
