# Tasks

## 1. Connection cancellation fix

- [x] 1.1 Make `Connection.closed` volatile, have `close()` set it before `interrupt()`, and have the execution cancel its context right after publishing it when `closed` is set (design D3); verify with a new `Connection` test that a close racing the start of `execute` (seeded, bounded iterations) always fails with `LBJ-processor-execution-cancelled` or completes, and never runs after an observed close
- [x] 1.2 Run the existing `main` connection, memory, and cancellation tests (`DatabaseMemoryTest`, `ReadOnlyApiTest`, the processor cancellation harness) and verify they still pass

## 2. Client types and error mapping

- [x] 2.1 Add package `main.client` with `ClientException` (code, message, span start/end, no cause), `ClientErrorCodes`, and `ClientTable` with its `Column` record and `STRING|INT64|BOOL` column type (design D1); verify with unit tests for defensive copies, null `STRING` cells, and length mismatch rejection
- [x] 2.2 Implement `ClientErrors.map` per the design D6 table, including the rethrow of `VirtualMachineError`; verify with unit tests covering parser span and native text, binder span and text, unsupported diagnostic ID, execution diagnostic ID, open failures, and the internal fallback naming the original type
- [x] 2.3 Add `MainContracts` entries for every new public type and the placeholders `LBJ-main-client-parameters` and `LBJ-main-client-export`, add their architecture-map lines, and regenerate `support-matrix.json` with `writeSupportMatrix`; verify `MainContractsTest`, `ArchitectureMapTest`, and `SupportMatrixTest` pass

## 3. Session, handles, and execution

- [x] 3.1 Implement `ClientSession.open(String)` (owning) and `over(Database)` (borrowing), handle encoding, the process-wide session counter, and handle classification (design D4); verify with tests for never-issued, zero, negative, foreign (including a second session over the same database), and stale handles, each with its distinct code
- [x] 3.2 Implement `prepare` with a per-handle `Connection`, the zero/non-zero parameter-address rule, and the prepared state (design D2); verify with tests that a prepared handle holds no `CLIENT_RESULTS` bytes, that a syntax error returns a span and creates no handle, and that a non-zero address fails with `LBJ-main-client-parameters`
- [x] 3.3 Implement `run` with CAS state transitions, at most one run per handle, and failure mapping (design D3, D5); verify with tests for success holding the result holder, the second run and concurrent run rejected with invalid-state, and an execution failure leaving a failed handle with no bytes
- [x] 3.4 Implement `cancel` from any thread (prepared → cancelled, running → connection close, terminal → no-op); verify with cross-thread tests: cancel during a slow run fails within the join timeout, cancel before run fails without running operators, a seeded race of cancel against run start, and cancel after success keeping the result
- [x] 3.5 Implement `closeResult` and session `close` with the shared `joinTimeout` deadline, run-side release after close, prepare-vs-close publish-then-check, and closing an owned database last (design D5); verify with close-ordering tests: close while running, session close with prepared/running/succeeded handles, calls after close, a seeded prepare-vs-close race, an owned database closed, and a borrowed database still open; every test asserts `CLIENT_RESULTS` drains to zero
- [x] 3.6 Add a concurrent-sessions test: several sessions over one database run and cancel queries on several threads with bounded timeouts, and verify there is no cross-session handle resolution and no leaked holder at database close

## 4. Session tables

- [x] 4.1 Add `Parser.completions(text, cursor)` in `:parser` over an ATN walk of the generated parser (design D7); verify with parser unit tests for the keyword after `MATCH (n) `, the identifier expectation after `:` and `.`, empty text, malformed text returning normally, and cursor bounds
- [x] 4.2 Implement `ClientSession.completions`, merging grammar keywords with catalog node, relationship, and property names, filtered case-insensitively and ordered by kind then name; verify with the spec scenarios `MATCH (n) RET` → `RETURN`@10 and `MATCH (n:Per` → `Person`@9 on a committed fixture database, plus invalid-cursor rejection
- [x] 4.3 Implement `catalog()` with the design D8 columns, including the effective index mode, widening the needed `Database` accessors to documented `public`; verify with a test on a committed fixture that checks the primary-key row and index mode, and deterministic repeated output
- [x] 4.4 Implement `explain(query, mode)` for modes 0 and 1 and invalid-mode rejection; verify with tests that the lines equal `PreparedStatement.explain()` and `explainCodegen()`, that nothing executes and no result bytes are held, and that mode 2 fails with invalid-argument
- [x] 4.5 Implement `profile(handle)` and `memoryStatus()` long-format tables; verify that the profile has a row for every plan operator after success and fails with invalid-state before run, and that the memory status lists an open result's holder in `CLIENT_RESULTS` with its bytes
- [x] 4.6 Implement the `exportStream` placeholder (validate the handle, then fail with `LBJ-main-client-export` without touching the address); verify with a test that the handle stays readable afterwards

## 5. Integration gates

- [x] 5.1 Run `timeout 600s ./gradlew :parser:test :main:test --no-daemon` and verify they pass
- [x] 5.2 Run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 600s ./gradlew check --no-daemon`, verify both pass, and run `git diff --check`
- [x] 5.3 Confirm with `git status --porcelain` that every implementation, test, spec, and regenerated manifest file of this change is tracked for the maintainer's commit

## Workflow follow-up

- The maintainer commits from the host; the container cannot commit.
- Archive the change after review, syncing `main/client-session` into `openspec/specs/`.
