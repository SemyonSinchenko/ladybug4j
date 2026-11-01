# Tasks

## 1. Pinned oracle and contract

- [x] 1.1 Confirm the maintainer has moved the `ladybug/` checkout to tag `v0.22.1` on the host (`git -C ladybug describe --tags --exact-match` prints `v0.22.1`). Stop and ask if it does not.
- [x] 1.2 Re-verify every row of design Decision 2 and every Decision 8 item against the checkout at the tag, using `diff` with a `v0.21.1` source archive. Verify by recording each confirmed fact, with its source line, in a scratch table under `.agents-memory/`. Stop and escalate on any fact that differs from design.md.
- [x] 1.3 Download the released `lbug_cli-linux-x86_64.tar.gz` and `liblbug-linux-x86_64.tar.gz` of `v0.22.1` through the existing oracle tooling (`benchmark/harness/fixtures/fetch_ladybug.py` / `tools/lbug_oracle.py`). Update the pinned asset URLs and SHA-256 there. Verify that the binary reports `Lbug 0.22.1` and that the identity record is written.
- [x] 1.4 Propose the contract edit `NATIVE_TAG = "v0.22.1"`, `STORAGE_VERSION = 49` in `NativeFormat`, plus its Javadoc provenance path, to the maintainer, and stop until it is approved. After approval, apply it with the regenerated `contract.sha256`. Verify that the contract-surface tests and the architecture test pass.

## 2. Fixture root and generators

- [x] 2.1 Point every generator in `tools/generate-*-fixtures.py`, `tools/mid_scale_fixture.py`, and `tools/verify-provenance.py` at `fixtures/native-v49/` and tag `v0.22.1`. Make each generator refuse any other checkout or asset. Verify with `python3 tools/test_offline_check.py` and each generator's `--check` against a scratch output.
- [x] 2.2 Add the new generator cases from design Decision 4:
  - a LIST-partitioned table with keyed and unkeyed children;
  - header negatives for storage versions 47, 48, and 50;
  - WAL fixtures with type 19, alter, a mid-file checkpoint taken while a second connection pins the WAL, and several checkpoint markers;
  - column-range corruption negatives;
  - an ART entry-list negative.

  Verify that the manifests list each case in their required-coverage checklists.
- [x] 2.3 Regenerate every fixture set into `fixtures/native-v49/`, and delete `fixtures/native-v47/` in the same change. Verify with `make compatibility-fixtures JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64` and every generator's `--check`. Keep the run bounded: no SF1, and the mid-scale fixture only at its committed size.
- [x] 2.4 Replace every `fixtures/native-v47` literal in Java, Gradle, Python, and Javadoc with `fixtures/native-v49`. Verify that `grep -rn "native-v47" --exclude-dir=ladybug --exclude-dir=archive .` finds only the delta that removes `format/native-v47`.
- [x] 2.5 Rewrite `fixtures/native-v49/provenance/*.md` for `v0.22.1` (design Decision 3). Add `version-47-to-49-diff.md` with every audited path as changed (with its exercising fixture) or audited-unchanged, and restate the version-info deleted-slot fact as written in v49. Verify with `tools/verify-provenance.py` and with a test for the "Audited paths are complete" scenario.

## 3. Format and catalog decoders

- [x] 3.1 Make header validation accept only the contract version 49, with unchanged diagnostic text (`format/native-v49`). Verify with header tests over the valid page zero and the version 47, 48, and 50 negatives.
- [x] 3.2 Decode the partition child's `listPartitionKey`, and accept `StorageFormat` codes 0–2 while rejecting others (`catalog/native-metadata-read`). Verify with catalog tests over the partitioned fixture and a derived out-of-range storage-format negative.
- [x] 3.3 Add the node-table scan refusal for a non-zero storage format, matching the existing relationship-group refusal. Verify with a storage test over a synthetic `ICEBUG_DISK`/`LANCE` node-table payload: the scan fails with the stable unsupported diagnostic before any page is read.
- [x] 3.4 Run the catalog native-oracle comparison and the parameterized-type fixture tests against the v49 fixtures. Verify that `./gradlew :catalog:test` passes.

## 4. Storage statistics, scans, and visibility

- [x] 4.1 Decode the v48 column-range block for node tables and relationship directions, and expose `(min, max)` in planner statistics. Reject flag bytes other than 0 or 1 and inverted ranges (`storage/planner-statistics`). Verify with statistics tests that compare the ranges bit for bit with the manifest's native values, and with the two corruption negatives.
- [x] 4.2 Add `avgDegree` to the relationship-direction statistics, and check degree statistics on the regenerated deletes fixtures against native (design Decision 8, item 12). Verify with direction-statistics tests.
- [x] 4.3 Run the node-scan, CSR-scan, visibility, and mid-scale suites on the v49 fixtures, including the version-info deleted-slot encoding. Verify that `./gradlew :storage:test` passes, and update or add the allocation-budget tests for any decoder hot path that changes.

## 5. Indexes

- [x] 5.1 Record that the pre-0.21 STRING-key legacy probes are not ported, because Ladybug4j rebuilds STRING primary keys and never probes native STRING hash slots (maintainer decision, design Decision 5, `storage/indexes`). Verify that the delta states the accepted divergence and that no legacy-probe scenario remains.
- [x] 5.2 Verify that the ART entry-list negative is rejected with the stable legacy-ART diagnostic, and that every index lookup fixture passes on v49 (`./gradlew :storage:test --tests '*Index*'`).

## 6. WAL inspection

- [x] 6.1 Decode the owner-catalog trailer: for decoded records after the body, and for opaque-bodied records by the eight-zero-byte rule (design Decision 6). Verify with WAL tests for a valid trailer, an absent trailer on a decoded record, an overlong length, a NUL byte, trailing bytes, and a non-empty trailer on an opaque record.
- [x] 6.2 Add record type 19, the checkpoint `bundleFormatVersion` (reject values above 2), and mid-file and multiple checkpoint classification (`storage/wal-read`). Verify with tests over the regenerated WAL fixtures, covering every record type and each checksum remainder.

## 7. Optimizer statistics and passes

- [x] 7.1 Reorder the pass sequence to the `v0.22.1` order, and remove the `Flatten` case and the re-factorize step of unnecessary-distinct removal. Verify that the pass-list test matches the regenerated optimizer manifest, and add a test that no flatten remains for a removed distinct.
- [x] 7.2 Narrow unnecessary-order-by removal to `COUNT(*)`-only keyless aggregates with no filter in between, and re-emit the top-k limit above a multiplicity reducer. Verify with hand-built plan tests for both scenarios.
- [x] 7.3 Port range selectivity into the cardinality estimator (design Decision 7). Verify with hand-computed estimator tests for every comparison form, a mirrored literal, a cast-wrapped property, a single-valued column, clamping, and the no-range fallback, and with equality against the manifest's native `EXPLAIN LOGICAL` cardinalities.
- [x] 7.4 Port the intersection SIP change and the WCOJ connectivity rule (design Decision 8, items 5 and 6). Verify with SIP and enumeration tests on the cyclic benchmark queries against the regenerated planner and optimizer captures, except the intersection probe shapes of q30 and `hj-two-key-cycle`, which Java's enumeration never produces; that parity moved to change 53 (maintainer decision).

## 8. Primary-key lookup join

- [x] 8.1 Add the logical lookup-join operator, its schema, validator rules, and native `LKP(...)` plan encoding (`planner/logical-query`). Verify with plan-validator and encoding tests.
- [x] 8.2 Add the lookup-join candidate to join-order enumeration, with the native conditions and `computeLookupJoinCost` (`optimizer/graph-aware`). Verify with tests for each condition boundary (1024 rows, two extends, untrusted operators, missing degree stats, the uncertainty ratio) and with the chosen benchmark plans costing the same as the native captures, native's plan being among the enumerated plans on an exact cost tie (maintainer decision).
- [x] 8.3 Map and execute the lookup join as a streaming operator that resolves the internal-ID key directly to an offset (table-ID, bounds, and visibility checks, no index probe) and reads the node column readers (`processor/pipeline-runtime`). Verify with execution tests (matched rows; null, other-table, out-of-range, and deleted keys; every index mode giving the same result with no index probe; one and four workers; cancellation and close-order cleanup) and a `ThreadMXBean` allocation-budget test for steady-state batches.

## 9. Binder and parser

- [x] 9.1 Rewrite `COUNT(n.pk)` and `COUNT(DISTINCT n.pk)` to count the internal ID for single-table nodes, keeping the column name (`binder/query-binding`). Verify with binder tests for Q11, Q21, a non-key count, and an unlabeled multi-table count, and with the regenerated binder captures.
- [x] 9.2 Resolve ORDER BY keys by an aliased item's expression text after aggregation or DISTINCT. Verify with binder tests and the regenerated binder captures.
- [x] 9.3 Keep the sign in negated numeric literal raw names, and update `LiteralTransformTest` (`parser/cypher`). Verify with parser tests and the regenerated parser captures.
- [x] 9.4 Insert `GROUPED_REACHABLE_COUNT` into `LogicalOperatorType` with native ordinals. Verify that the operator-code test matches the tag's enumeration and that the operator stays unmapped.
- [x] 9.5 Regenerate the native function name list for `v0.22.1` with `tools/extract-native-function-names.py`, renamed with the tag. Verify that a query calling `LIST_MIN` gets the not-implemented diagnostic.
- [x] 9.6 Verify that no CAST predicate is pushed into zone maps (design Decision 8, "checked"), with a scan-predicate test.

## 10. Semantic captures and changed expectations

- [x] 10.1 Run the expression, string-kernel, planner, and pipeline suites against the re-captured `v0.22.1` expectations. Verify that `./gradlew :expression:test :function:test :planner:test :processor:test` passes.
- [x] 10.2 Fill design.md "Changed expectations" with one row per differing expectation and its upstream cause. Verify that every row cites a design Decision 2 or 8 item, and stop and escalate on any difference without a cause.
- [x] 10.3 Run the opt-in native differential run (`make differential-test JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64`) against the `v0.22.1` oracle at its bounded default scope. Verify that it passes, and record the scope run.

## 11. Normative text, support matrix, and checkpoint record

- [x] 11.1 Update `openspec/README.md`, `openspec/config.yaml`, and `AGENTS.md` to `v0.22.1` and storage version 49. Grep the pending change drafts for `v0.21.1` and report any hits to the maintainer instead of editing them. Verify with `grep -rn "v0\.21\.1\|version 47"` over those files.
- [x] 11.2 Update every `support-matrix.json` `since`/scope text that names `v0.21.1`, re-claim F0, W0, F1, I0, F2-HASH, and F2-ART for storage version 49, and add entries for the lookup join and range-based estimation. Regenerate it with `make support-matrix` and `build-manifest.json` with `make build-manifest`, and verify that the matrix tests pass.
- [x] 11.3 Run the `lbug_cli` `v0.22.1` checkpoint compatibility run outside `check`, as change 38 did, and record it in design.md "Native checkpoint record (v0.22.1)" (`storage/page-access`). Verify that the record shows the native open succeeded and that Ladybug4j validation failed with `LBJ-storage-database-changed`.
- [x] 11.4 Run the Python package tests that read fixtures (`python/tests`, through the existing make target). Verify that they pass against `fixtures/native-v49`.

## 12. Integration gates

- [x] 12.1 Run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Verify that all pass, comparing any failure in a known-flaky test with baseline HEAD before attributing it.
- [x] 12.2 Run `openspec validate 88-retarget-native-v0-22-1 --strict`, and confirm with `git status --porcelain` that no file belonging to the change is untracked. Report the files changed, the tests run, and the tests not run.

## Workflow follow-up

- Archive the change once review is complete. At archive, edit the `## Purpose` sections of the main specs that still name `v0.21.1`, as directed by the maintainer's full-retarget decision, and delete the emptied `openspec/specs/format/native-v47/` directory.
- The maintainer commits from the host and verifies that the committed tree alone builds and passes.
