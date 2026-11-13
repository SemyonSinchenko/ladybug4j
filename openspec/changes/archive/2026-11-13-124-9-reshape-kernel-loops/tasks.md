# Tasks

## 1. Decisions

- [x] 1.1 Record in design.md the maintainer's decisions on narrowing K7, on the AGENTS.md edit, and on changes 129 and 132, with dates. Do not start task 3 before the K7 decision is recorded.

## 2. Microbenchmarks (design "Phase 1")

- [x] 2.1 Add focused JMH cases in `expression`, `codegen` and `storage` for compare, arithmetic, Kleene `AND`, bit-unpack per width, and ID fill, in the current and new shapes, over the fact, selectivity and null grid of the design. Run them locally for proportions and record the scope.
- [x] 2.2 Add the D10 Vector API compare kernel to the JMH set. Create `docs/not-for-humans/kernel-decisions.md` with its record format (machine, JMH config, densities, selections, win over the D2 scalar loop), and add the laptop proportions as provisional.
- [x] 2.3 Measure the generated-source and bytecode size of the expression module before and after a prototype of D1 on 5 representative overloads, and record the growth projection.

## 3. Interpreter kernels (design D1–D5)

- [x] 3.1 Rework `InterpreterKernelGenerator`: per-batch dispatch on exact facts; counted loops with final locals and linear addressing; one-pass branch-free filters (`INDEXED` and `BITMASK` outputs); word-at-a-time Boolean and validity outputs; dense evaluation over `BITMASK` only for total definitions; a selected-rows loop for fallible ones. Remove the `rowMask | fixedRow` addressing.
- [x] 3.2 Add `SelectionWriter.publishTrusted` (D4), use it only from generated loops, and keep validation in the checked lifetime mode.
- [x] 3.3 Add a totality flag to kernel descriptors, set by the generator from the definition (no failure companion, no division or conversion). Add a test that fails if a fallible definition is marked total.
- [x] 3.4 Add differential tests against the row reference evaluator for every implemented scalar overload, over every fact combination, tails of 0/1/63 rows, unaligned sliced bases, nulls in every operand, and errors at selected and unselected rows. Verify that error order equals the scalar evaluators'.
- [x] 3.5 Update the allocation-budget tests of the scalar engine. Verify that no object or heap array is allocated per batch beyond the documented shell constant.

## 4. Fused stages (design D6)

- [x] 4.1 Rework `StageEmitter`: dispatch at region entry, counted loops per combination, word-wise outputs, and a local `outNulls` word, within the existing per-region budgets. Keep the deferred first-error protocol for fallible nodes.
- [x] 4.2 Run the codegen differential, regression, CASE and adaptive tiering suites. Verify that results equal the scalar evaluators' and the explain and profile reports are unchanged except the new loop facts.

## 5. Segments and storage (design D7–D9)

- [x] 5.1 Replace the zero-length heap segments with one native zero-length segment, and add the architecture test forbidding `MemorySegment.ofArray` in main sources outside documented boundaries.
- [x] 5.2 Add the build-time block unpack generator and use it for full 32-value chunks. Verify equivalence with the per-value decoder for every width, offset and edge, and that the native-node-scan and CSR fixtures still match.
- [x] 5.3 Add the identity-run ID fill and the once-per-batch table-ID fill, and skip ID materialization for `count(*)` scans whose IDs no consumer reads. Verify with scan fixtures and allocation tests.

## 6. Stale requirements and documents (mandatory)

- [x] 6.1 Update every stale requirement listed in proposal.md through the spec deltas of this change, so that the main specs carry no single-flavor, never-read-unselected, or validate-every-publish rule contradicting the new contract after archive.
- [x] 6.2 Search all main specs, `openspec/README.md`, AGENTS.md, active change proposals (especially 129, 132, 133 and 134) and the Javadoc of the touched classes for further text stating one flavor per region, one loop per selection form, per-row bit setters as the kernel API, or `kernel-decisions.md` created by change 129. Add a MODIFIED delta for each spec hit. Update the README K7 line and the invariant. List AGENTS.md and draft-proposal hits for the maintainer.

## 7. AWS gate (design "Phase 3")

- [x] 7.1 Add a session profile to the kit for the gate, with an interleaved HEAD-against-change comparison per cell and the warm-up rule. Dry-run it locally.
- [x] 7.2 With an instance from the maintainer, run the gate and record calibrations, scope, G1–G5 with fact or noisy labels in design.md "Gate report". Maintainer decision 2026-11-13: the gate stops after the typed `small` phase; G3 (LDBC), the AWS micro-benchmarks, and the D10 keep-or-remove record move to the full measurement suite of change 124.10, and `kernel-decisions.md` keeps D10 pending until then.

## 8. Gates and archive

- [x] 8.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json`. (2026-11-13, dev container: checkFormat and `git diff --check` pass; `check` passes in every module, but `:main:test` exceeds its 10-minute task timeout in the container, where HEAD 5692753 alone takes 10 min 16 s; with a 40-minute timeout `:main:test` passes in 11 min 23 s. The maintainer runs the 600 s gate on the host before committing. Both generated files are unchanged.)
- [x] 8.2 Archive with `/openspec-archive-change`, syncing every delta. Verify that no stale requirement from task 6 remains in the main specs. The maintainer commits from the host.
