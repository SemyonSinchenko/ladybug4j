# Proposal

Depends on: 33-account-derived-structures-and-client-results.

## Why

The Python API and the TUI must share one base, and the in-process FFI boundary must
be as narrow as possible. A single Java facade designed for foreign callers keeps
Java objects, generics and exceptions off the boundary. It gives the TUI no private
data path and gives the boundary one place to validate inputs.

## What Changes

- **`ClientSession`** in a `client` package of `main`. It is primitive-in and
  Arrow-out:
  - `static ClientSession open(String databasePath)`, which owns its database, and
    `static ClientSession over(Database database)`, which borrows one;
  - `long prepare(String query, long paramsArrowStreamAddress)`, which returns a
    result handle at once; a non-zero parameter address fails as unsupported until
    the binder binds parameters and change 35 imports Arrow;
  - `void run(long resultHandle)`, which executes the prepared query on the caller's
    thread, bounded by the query timeout, so another thread already holds the handle
    it can cancel;
  - `void exportStream(long resultHandle, long arrowArrayStreamAddress)`, a stub
    until change 35;
  - `void cancel(long resultHandle)` and `void closeResult(long resultHandle)`;
  - `catalog()`, `completions(String text, int cursor)`,
    `explain(String query, int mode)`, `profile(long resultHandle)` and
    `memoryStatus()`. In this change they return Java-side tables; change 35
    switches them to Arrow export. `explain` modes are the physical plan and the
    code generation report, the two explanations that exist today.
- **Handles:** opaque `long` values checked against a session table with a generation
  number. A stale, foreign or closed handle fails with a stable diagnostic and never
  causes undefined behavior.
- **Errors:** only `ClientException` crosses, carrying a stable code, a message and a
  source span.
- **Threading:** methods are thread-safe, `cancel` works from any thread, also
  before `run` starts and while it runs, and every blocking call has a finite
  timeout. `Connection.close()` is fixed so that it also cancels an execution that
  has entered `execute` but not yet started its operators.
- **Lifetime:** closing a session cancels and closes its results, except results
  already exported, which stay valid until released.
- **Completions** use the tokens the grammar's ATN accepts at the cursor, plus catalog names.
- **Tests:** handle validation, error mapping, cross-thread cancellation, close
  ordering, and concurrent sessions.

## Non-goals

Arrow export (change 35); Python code (change 36).

## Capabilities

### New Capabilities
- `main/client-session`: the foreign-facing facade, handles, errors, and lifetime.

### Modified Capabilities
None.

## Impact

Adds the only foreign-facing entry point. `Database`/`Connection` remain the Java API.
The parser gains a completion helper that walks the generated parser's ATN.
`support-matrix.json` gains the client-session entries.
