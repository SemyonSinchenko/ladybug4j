# Tasks

## 1. Decisions

- [ ] 1.1 Record in design.md the maintainer's decision on reopening 104.5 D1 and on the AGENTS.md edit, with the date. Do not start task 3 before both are recorded.

## 2. Microbenchmarks (design "Phase 1")

- [ ] 2.1 Add focused JMH cases in `common`: shared-arena close against live and parked thread counts (1/5/17); N owners against one region with N slices plus one close (N = 20, 80); allocation cost per buffer for owner against slice; a sum loop over owner and region segments. Run the `smoke` preset locally for proportions, and record the scope and numbers in design.md. Use the results to choose the chunk size (64 KiB–1 MiB).

## 3. Prototype (design D1–D8)

- [ ] 3.1 Add `SegmentLifetimeMode.EXECUTION_REGION`, `ExecutionRegion` (per-worker bump chunks, 64-byte alignment, zeroed slices), the `ArrowSegments` slice factory under a given arena, and region-flagged owners. Verify with new unit tests: bounds per slice; stale access after execution end fails; no slice is reused within an execution; members read as fresh buffers.
- [ ] 3.2 Implement the execution-end order of D4, the exclusions and cap of D5 with fallback counters, and the D6 export guard. Verify with tests for each exclusion and for cap overflow, and with cancellation and failure tests whose governor balances return to zero.
- [ ] 3.3 Add the D7 metrics to `MemoryMetrics`, `PROFILE`, and the benchmark document's memory facts. Update `ExecutionOwnerBudgetTest` and its counts.
- [ ] 3.4 Run the ownership, race, leak, pool, cancellation and allocation-budget suites in `OWNER`, `CHECKED_LEASE` and `EXECUTION_REGION`. Verify that every result, diagnostic and counter other than arena counts is identical.
- [ ] 3.5 Select `EXECUTION_REGION` for execution governors in `Connection.admitQuery` behind an `ExecutionOptions` switch, default off until task 5.2. Verify that LDBC SF0.1 compatibility and the typed `tiny` native cross-check pass with the switch on.

## 4. Stale requirements (mandatory)

- [ ] 4.1 Update every stale requirement listed in proposal.md through the spec deltas of this change, so the main specs describe both models without contradiction after archive.
- [ ] 4.2 Search all main specs (`openspec/specs/**`), `openspec/README.md`, AGENTS.md and the Javadoc of `common/memory` for further text that states one arena per owner, immediate physical release, or immediate release of a replaced buffer. Add a MODIFIED delta for each spec hit, and list non-spec hits for the maintainer.

## 5. AWS gate (design "Phase 3")

- [ ] 5.1 Add a session profile to the kit for the gate: interleaved HEAD against the change per cell, with the cells, warm-up rule and `/proc/interrupts` TLB readings of the design. Dry-run it locally with short settings.
- [ ] 5.2 With an instance from the maintainer, run the gate. Record calibrations, scope and H1–H5 with fact or noisy labels in design.md "Gate report". If the kill criterion applies, keep the metrics, leave the switch off, and record that. Otherwise make `EXECUTION_REGION` the default for execution governors.

## 6. Gates and archive

- [ ] 6.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json`.
- [ ] 6.2 Archive with `/openspec-archive-change`, syncing every delta. Verify that no stale requirement from task 4 remains in the main specs. The maintainer commits from the host.
