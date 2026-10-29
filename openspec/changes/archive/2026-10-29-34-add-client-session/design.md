# Design

## Context

See `proposal.md` for the motivation. The facts below shape the approach.

- `Connection.execute` (`main/.../Connection.java`) is synchronous and runs one execution per
  connection at a time. `Connection.interrupt()` cancels only an execution whose
  `ExecutionContext` is already published in `running`. `Connection.close()` calls `interrupt()`
  and then sets a plain, non-volatile `closed` field. So a close that lands after `requireOpen()`
  but before `running.set(context)` is lost, and the execution runs to completion.
- `QueryResult` already owns its rows in a `CLIENT_RESULTS` holder `result <executionId>` and
  releases them exactly once on `close()` (change 33).
- The binder rejects `PARAMETER` expressions, and the parser rejects `EXPLAIN`/`PROFILE` syntax
  as unsupported. Arrow C Data arrives in change 35.
- `ParserException` and `BinderException` carry native message text and a `SourceSpan` in code
  points. `UnsupportedFeatureException` and `QueryExecutionException` carry stable
  `diagnosticId()`s.
- The finite timeouts already exist: `ExecutionOptions.queryTimeout()` and `joinTimeout()`, and
  `DatabaseOptions.memoryWaitTimeout()`. The contract surface (`Limits`) is human-owned and is not
  changed.
- The ANTLR-generated parser classes are internal to `:parser`. `main` sees only `Parser`.

## Goals / Non-Goals

**Goals:**
- One concrete `ClientSession` class whose public methods take and return only primitives,
  `String`, `ClientTable`, and `ClientException`.
- Handle validation that cannot be fooled by stale, foreign, or forged values.
- Cancellation that is race-free against the start of an execution.

**Non-Goals:**
- No asynchronous execution or session-owned threads. The caller's thread runs the query
  (maintainer decision: option B).
- No Arrow structures. `ClientTable` is a heap table. Change 35 replaces its use on the boundary
  with Arrow export of the same schemas.
- No session-level configuration surface. Database options stay the defaults for
  `open(path)`. Change 37 adds configuration.

## Decisions

### D1. Package and types

The new package is `io.github.semyonsinchenko.ladybug4j.main.client` in `:main`, with these
public types:

- `ClientSession`: final; `AutoCloseable`.
- `ClientException`: final `RuntimeException`, with `code()`, `spanStart()`, `spanEnd()`. It
  carries no cause, so no Java object of another type crosses. For internal failures the original
  exception's class name and message go into the message.
- `ClientTable`: record of `List<ClientTable.Column>`. `Column` is a record (name, `ColumnType`,
  values), and `ColumnType` is an enum `STRING | INT64 | BOOL`. Values are `String[]`, `long[]`,
  or `boolean[]`, copied defensively. The tables are diagnostics-sized, not data-sized, so a heap
  representation is acceptable at this boundary.
- `ClientErrorCodes`: `static final String` codes only.

Each public type gets its `MainContracts` support entry, its architecture-map line, and a
`support-matrix.json` regeneration. `ClientSession` is `partial`: export is a placeholder.

**Alternative:** put the facade in `:tools` or a new subproject. Rejected: it is the
`main`-layer API for foreign callers, the counterpart of native `c_api`, which the architecture
map already maps to `:main`.

### D2. Execution flow: one `Connection` per handle

`prepare` creates a dedicated `Connection` for the handle and calls `connection.prepare(query)`.
`run` calls `connection.execute(statement)` on the caller's thread and stores the `QueryResult`.
A connection per handle gives each handle its own interrupt target and its own execution slot.
`Connection` is a cheap object with no native state. The connection closes when the handle
closes.

**Alternative:** one connection per session. Rejected: it serializes all runs of a session, and
a cancel could hit a different handle's execution.

### D3. Race-free cancellation through `Connection.close()`

`Connection` is fixed as follows:

- `closed` becomes `volatile`.
- `close()` sets `closed = true` and then calls `interrupt()`.
- `executeAdmitted`, right after `running.set(context)`, checks `closed` and cancels the context
  if it is set.
- `execute` keeps its `requireOpen()` check at entry.

Both sides write their own variable and then read the other's volatile, so under the Java memory
model at least one side observes the other. Either the close sees the published context and
cancels it, or the execution sees `closed` and cancels itself before any operator runs. A closed
connection rejects new executions, which fixes the window for plain Java callers as well.

`ClientSession.cancel(handle)` then works as follows:

- It sets the entry's `cancelRequested` flag.
- It calls `entry.connection.close()`, which never waits.
- `run` maps any failure, including `IllegalStateException("connection is closed")` from a cancel
  before run, to the cancellation code `QueryExecutionException.CANCELLED` whenever
  `cancelRequested` is set.
- A cancelled prepared handle moves straight to `CANCELLED`, so its `run` fails without touching
  the connection.

**Alternative:** pass a cancellation token into `Connection.execute`. Rejected: it adds a new
type and a public overload for a problem that is really a `Connection` bug.

### D4. Handle encoding and table

- `handle = (sessionId << 40) | sequence`.
- `sessionId` lies in `[1, 2^23)` and comes from one process-wide `AtomicLong` in `ClientSession`.
  This is the only static state. It is justified because the requirement itself is
  process-wide: a foreign handle must never resolve in another session.
- `sequence` lies in `[1, 2^40)` and comes from a per-session counter. It is never reused, and
  exhausting either counter fails deterministically.
- The never-reused sequence plays the role of the proposal's generation number. A closed slot
  can never be confused with a later one, so no separate generation field is needed.
- Classification:
  - `handle <= 0` → invalid;
  - high bits ≠ own `sessionId` → foreign;
  - `sequence` greater than the highest issued → invalid;
  - issued but absent from the table → stale.
- The table is a `ConcurrentHashMap<Long, Entry>`. Each entry's state is an `AtomicReference`
  over an enum `PREPARED | RUNNING | SUCCEEDED | FAILED | CANCELLED | CLOSED`. Transitions are
  CAS-only, so no lock is ever held across execution, and no lock acquisition needs a timeout.
  Boxed `Long` keys are fine: this is per-handle, not per-row, state.

### D5. Close ordering

- **`closeResult`:** CAS to `CLOSED`, remove the entry from the table, and close the connection
  (which cancels a running execution). If the state was `RUNNING`, wait on the entry's
  completion latch for up to `joinTimeout`.
- **The run thread:** when the execution ends, it tries CAS `RUNNING → SUCCEEDED`. If that fails
  because the entry is now `CLOSED`, it closes the `QueryResult` itself. So the result is
  released exactly once on every path, including after a close that timed out.
- **Session close:** set a volatile `closed`, then close every entry as above, with one shared
  deadline of `joinTimeout`, then close an owned database.
- **`prepare` racing session close:** `prepare` inserts its entry, then re-reads `closed`. If the
  session is closed, `prepare` closes the entry itself and fails with session-closed. This is the
  same publish-then-check pattern as D3.

Export does not exist yet, so the exported-results exception to session close is specified now
and first exercised in change 35.

### D6. Error mapping

One `ClientErrors.map(Throwable, String query)` method is used by every public method:

| Source | Code | Span |
|---|---|---|
| `ParserException` | `LBJ-client-parser` | its span |
| `BinderException` | `LBJ-client-binder` | its span |
| `UnsupportedFeatureException` | its `diagnosticId()` | `-1` |
| `QueryExecutionException` | its `diagnosticId()` | `-1` |
| `PendingArtifactException`, `FormatException` at open | `LBJ-client-open` | `-1` |
| handle, session, argument, and state checks | `LBJ-client-{invalid,foreign,stale}-handle`, `-session-closed`, `-invalid-state`, `-invalid-argument`, `-timeout` | `-1` |
| any other `RuntimeException` or `Error` | `LBJ-client-internal` | `-1` |
| `VirtualMachineError` | rethrown unchanged | — |

Two further placeholders get support entries: the parameter diagnostic
`LBJ-main-client-parameters` and the export diagnostic `LBJ-main-client-export`. Both are
`UnsupportedFeatureException`s mapped by the same rule.

### D7. Completions in `:parser`

A new public `Parser.completions(String text, int cursor)` returns a `Completions` record: the
accepted keywords, the kind of identifier position (`NONE`, `NODE_LABEL`, `REL_TYPE`, `PROPERTY`,
or `OTHER`), and the replace start. It works as follows:

1. Find the word start by scanning identifier code points left from the cursor.
2. Lex `text[0, wordStart)` and keep the default-channel tokens. A lexer error yields no
   candidates.
3. Walk the generated parser's ATN from the start rule `iC_Statements` over those tokens. A
   configuration is an ATN state plus an immutable stack of rule-return states. The closure
   follows epsilon, action, and predicate transitions, pushes on rule transitions, and pops at
   rule stops. Predicates, including the precedence predicates of left-recursive rules, are
   taken as true, which can only over-approximate. Configurations are deduplicated per step. An
   empty configuration set means the prefix is malformed, which yields no candidates.
4. After the last token, the expected tokens are the labels of the consuming transitions of the
   remaining configurations. A keyword is a token whose lexer rule spells one upper-case word.
   That word, read from the lexer ATN, is its display text, and lexing it back must yield the
   same token. A keyword that is accepted only inside `iC_NonReservedKeywords`, that is, only as
   an identifier, is not offered as a keyword.
5. The identifier kind comes from the rule stacks of the configurations that accept
   `UnescapedSymbolicName`. The innermost `oC_NodeLabels` gives a node label,
   `oC_RelationshipTypes` a relationship type, and `oC_PropertyLookup` or `oC_PropertyKeyName` a
   property. Any other stack gives `OTHER`. When the stacks disagree, the result is `OTHER`.

`ClientSession` adds catalog names by kind: node table names for a node label, relationship names
for a relationship type, property names for a property, and all three for `OTHER`.

Text is never executed, and malformed text yields an empty result instead of a failure.

**Why not ANTLR's error-state expected tokens:** `parser.getExpectedTokens()` at the first error is
too coarse under ALL(*) prediction. The clause loop is one decision whose lookahead covers the whole
`MATCH` clause, so the error is reported at the clause start, never inside `oC_NodeLabels`. See
`completion-findings.md`.

**Alternatives:**
- Insert each candidate token and reparse. Rejected: the keywords are exact, but the identifier
  kind is lost because prediction fails before the identifier is consumed.
- The antlr4-c3 library. Rejected: it adds a dependency for about two hundred lines of code.
- A keyword list and regex heuristics in `main`. Rejected: heuristics drift from the grammar.

### D8. Tables

- **`catalog()`:** columns `table STRING`, `kind STRING (NODE|REL)`, `property STRING`,
  `type STRING`, `support STRING`, `primary_key BOOL`, `index_mode STRING?`. The index mode
  comes from `IndexStore.descriptors(tableId)`, the effective mode at call time. Rows are ordered
  by native catalog set order, then property order.
- **`completions`:** `candidate STRING`, `kind STRING (KEYWORD|LABEL|REL_TYPE|PROPERTY)`,
  `replace_start INT64`.
- **`explain`:** `line STRING`.
- **`profile`:** `pipeline INT64`, `operator INT64`, `operator_name STRING`, `metric STRING`,
  `value INT64`, from `QueryProfile`. This long format keeps the schema stable as metrics are
  added.
- **`memoryStatus()`:** `section STRING (BUDGET|POOL|HOLDER)`, `name STRING`, `pool STRING?`,
  `metric STRING`, `value INT64`, from `MemoryStatus`.

`Database` gains package-private accessors only where `main.client` needs them. Because
`main.client` is a different package, the needed accessors (`catalog()`, the index store's
descriptors, `options()`) become `public` with Javadoc stating that they are for in-process
facades. No other API widens.

## Risks / Trade-offs

- [A cancel during `prepare` is not honored until `run`] → `prepare` is bounded planner work. A
  cancel arriving during `prepare` cannot happen anyway, because the caller does not have the
  handle yet.
- [The ATN walk takes predicates as true, so it can over-approximate] → Completions are advisory,
  and tests pin the documented positions (after a pattern, after `:`, after `.`, empty text).
- [The walk's configuration sets grow with grammar ambiguity] → They are deduplicated per token,
  are bounded by ATN states times distinct stacks, and live only for the call.
- [`closeResult` timing out leaves a run finishing in the background] → The run thread releases
  the result on its own (D5), the leak tests assert that `CLIENT_RESULTS` drains, and the timeout
  is the existing `joinTimeout`.
- [The static session counter is global state] → It is a single `AtomicLong` used only for
  identity, never for data or ownership.
- [Widening `Database` accessors to `public`] → This is limited to read-only snapshots that are
  already immutable records. They are documented, and no lifetime transfers.
