# Tasks

## 1. WAL inventory (design D2)

- [x] 1.1 Locate or download the identity-verified `v0.22.1` `lbug_cli` release asset that `tools/generate-wal-fixtures.py` uses, and check its SHA-256 against `fixtures/native-v49/wal/wal-manifest.json` (`oracle.assetSha256`). Verify: the binary reports `Lbug 0.22.1`. If the asset cannot be obtained, stop and report; do not use another oracle.
- [x] 1.2 Write the inventory driver under `.agents-memory/71-wal-inventory/` (no committed file). It runs workloads W1–W7 in modes L1–L3 on fresh databases, with `timeout` on every CLI call and small row counts. Verify: one dry run of W2×L1 leaves `<db>.wal`, and W2×L3 leaves none.
- [x] 1.3 Run every workload × mode, then run `timeout 60s build/install/ladybug4j/bin/ladybug4j wal inspect --json` on each WAL left behind. Collect artifact presence, WAL bytes, record count per type, committed transactions, and support status per record. Verify: every L1/L2 cell has an inspection report with no `FAILED`/`UNSUPPORTED` record, or the failure is listed as a finding.
- [x] 1.4 For W1, check whether COPY emits `TABLE_INSERTION_RECORD`s or only `COPY_TABLE_RECORD`, and how the copied rows reach the data file when native replay of `COPY_TABLE` does nothing (read `ladybug/src/storage/wal/records/` and the COPY commit path at the tag). Verify: the finding cites the source file and function.
- [x] 1.5 Check D1's reopen condition: does any L3 (default settings, clean exit) cell leave a WAL, frozen WAL, or shadow? If yes, stop and escalate to the maintainer with the cell and artifact before continuing. Verify: an explicit yes/no recorded in task 2.1.

## 2. Decision record (design D1, D3, D4)

- [x] 2.1 Add an `## Inventory results` section to `design.md` with the workload × mode table (artifact presence, WAL bytes, records per type, transactions, support status), the COPY finding, and the L3 control result. Verify: every number in the section comes from the task 1.3 run, and the section states the oracle asset SHA-256 and the date.
- [x] 2.2 Refine D3 and D4 with the measured record kinds: note which kinds never appeared, and update the estimate. Verify: D4 names its follow-up changes in order and states what they exclude.
- [x] 2.3 In `openspec/README.md`, record the maintainer's decision (option (a)) in place of "change 71 records the decision" in the normal-open paragraph and in the Parked list, and state the reopen condition from D1. Verify: `grep -n "change 71" openspec/README.md` shows only decided wording.

## 3. People-facing refusal (spec delta `storage/wal-read`, design D5)

- [x] 3.1 Rewrite the message built by `PendingWalArtifacts.requireClean` to the D5 text: every detected path in active WAL, frozen WAL, shadow order, the not-checkpointed explanation, and the read-write open or `CHECKPOINT` remediation. Remove the capability-level name and the deletion advice, and update the class Javadoc to match. Verify: `storage` compiles, and read-snapshot acquisition still uses the same builder.
- [x] 3.2 Update `PendingWalArtifactsTest` and `ReadSnapshotTest` to the spec delta scenarios: each artifact path is named; all three together appear in order; the message contains `CHECKPOINT` and `read-write`; it contains no `W0`, `F0`, class name, or `remove`/`delete`/`rename` wording; open and snapshot messages are identical; no artifact is mutated. Verify: `timeout 600s ./gradlew :storage:test --tests '*PendingWalArtifactsTest' --tests '*ReadSnapshotTest' --no-daemon` passes.
- [x] 3.3 Find every other test or surface that matches the old text (`grep -rn "does not replay or recover\|pending write-ahead\|confirming native"` outside `ladybug/`, excluding the `wal inspect` report fields that design keeps), and update any matching assertions, for example in `main` (`ReadOnlyApiTest`, `ClientErrorsTest`), `tools` (`InspectorTest`), `transaction` (`ReadOnlyTransactionTest`), and the Python tests. Verify: the grep finds no old text outside the kept `wal inspect` fields, and the focused tests of every touched module pass under `timeout`.
- [x] 3.4 Update the `PENDING_ARTIFACTS` support entry scope in `StorageContracts` from "names every detected artifact class" to the new behavior, then regenerate with `make support-matrix JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64` and `make build-manifest`. Verify: the support-matrix and build-manifest checks in `./gradlew check` pass.

## 4. Gates

- [x] 4.1 Run `openspec validate 71-decide-wal-replay --strict` and `git diff --check`. Verify: both are clean.
- [x] 4.2 Run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 600s ./gradlew check --no-daemon`. Verify: both pass; known flaky tests are rerun alone before blaming the change.
- [x] 4.3 Run `git status --porcelain`. Verify: nothing from `.agents-memory/` is staged or referenced, and every changed source, test, spec, and manifest file belongs to this change.

## Workflow follow-up

- The maintainer commits from the host (the container has read-only `.git`), then archives the change and syncs the `storage/wal-read` delta.
- WAL replay stays parked; reconsider only under the reopen condition recorded in design D1.
