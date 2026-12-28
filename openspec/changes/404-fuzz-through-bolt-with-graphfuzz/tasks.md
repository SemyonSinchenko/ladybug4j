# Tasks

## 1. Feasibility

- [ ] 1.1 File the upstream issue (read-only engine, external per-round load, per-query timings);
      decide fork or upstream from the answer.
- [ ] 1.2 Check `schema.rs`, `corpus.rs`, `check.rs` and `results.jsonl` at the pinned commit; check
      whether `lbug` 0.22.3 writes storage version 49; check `SHOW INDEXES`, `db.awaitIndexes`,
      `EXPLAIN`, `BEGIN`/`ROLLBACK` over ladybug4j Bolt.
- [ ] 1.3 Write the design: host sizes, `jobs`, session split, timing thresholds and repeats.

## 2. Harness

- [ ] 2.1 Read-only mode in graphfuzz (upstream or pinned fork): no wipe, no fixture load, no writes
      for a preloaded engine.
- [ ] 2.2 Fixture export to a native `v0.22.1` database through the released oracle, with a manifest
      (asset URL and SHA-256).
- [ ] 2.3 Runner with timeouts on every step and a `make` target; config for ladybug4j over Bolt.
- [ ] 2.4 Performance replay: ladybug4j vs native vs a baseline jar, noise cell first, outlier
      thresholds from the design.
- [ ] 2.5 Session monitoring: server log, JFR, memory and admission status, crash and leak capture.

## 3. Sessions

- [ ] 3.1 Local 10-minute smoke session, one seed; fix harness defects.
- [ ] 3.2 AWS: two hosts, about 20 hours (host 1 fuzzing sessions; host 2 fuzzing, then timing
      replay on the idle host); seeds, budgets and hosts recorded; each session triaged before the
      next. Start and stop hosts only with a reason, and report each.

## 4. Findings

- [ ] 4.1 Classify every reduced reproducer (ladybug4j bug, native defect, false positive or
      dialect, unsupported feature, performance outlier).
- [ ] 4.2 Failing tests and draft stubs for ladybug4j bugs; `upstream-defects.md` rows for native
      defects; upstream reports for graphfuzz issues; drafts for common gaps and confirmed
      performance outliers.
- [ ] 4.3 Session table (scope, seeds, budget, queries run, findings per class) in
      `openspec/history/measurements.md` at archive.
