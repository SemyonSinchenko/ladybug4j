# Proposal

Depends on: 124-2-fix-allocation-rounding-above-chunk-size (exact admission sizes, which region
chunks rely on); 124-4-harden-benchmark-harness-limits-and-typed-data (the harness options the
gate uses). It also uses the archived memory model of changes 05, 15, 31, 104.3 and 104.5.

Evidence: `docs/not-for-humans/benchmark-2026-11-checkpoint.md` sections 5.1 and 6.

## Why

The change 124.1 attribution found that the largest single cost of a short query is closing
shared FFM arenas.

- **The mechanism.** Every `MemoryOwner` creates an `Arena.ofShared()` (`MemoryOwner.java:161`)
  and closes it at physical release (`:495-497`, `closeOwnerArena`). A shared close performs a
  thread-local handshake with every JVM thread.
- **The cost.** About 7–10 µs per close fully loaded, and superlinear in thread count: the
  JDK-8335480 review measured 52 µs at 1 thread and 2.2 ms at 16. The JDK team advises that
  shared arenas are only for long-lived lifetimes (panama-dev, July 2024). Lucene hit the same
  cost and grouped files into shared arenas (lucene#13325, PR #13570).
- **The counts.** q03 closes 20 arenas per execution, q01 49, q08 and q09 76, and about 175 at
  4 workers.
- **The share of wall time.** 71 % of q03, 54–57 % of q02 and q09, 32 % of q01. It is the main
  reason the gap grows with workers (q01: 27× at 1 worker, 102× at 7).
- **The bookkeeping around it.** One ArrowBuf, ledger, segment and lease per buffer, plus zeroing,
  adds another 5.8 %.

Change 104.5 cut owners by grouping buffers that share a lifetime (q08 −56 %). It rejected one
arena per scope (its design D1), because growing and spilled buffers would hold their bytes until
the scope ends. That objection can be met explicitly, as below.

The alternatives were evaluated and rejected (report section 6):
- `ArrowBuf` accessors without arenas: either unsafe or slower per row, and built on
  `sun.misc.Unsafe`, which JDK 24+ deprecates for memory access.
- An own layout over FFM: same bytes, same lifetime problem.
- Global-scope segments: forbidden since 104.3.
- Confined arenas: owners cross threads and are closed by cancellation.

## What Changes

- **A new segment lifetime mode `EXECUTION_REGION`** for the `EXECUTION` governor of a query
  execution (`Connection.admitQuery`).
  - The governor holds one `Arena.ofShared()` per execution.
  - Workers bump-allocate buffers as slices of region chunks: one Arrow buffer of a configured
    size, one governor reservation, drawn through the existing worker credit.
  - Every slice is a bounded segment inside the execution's arena.
- **Owners stay the logical authority.** A region member's `MemoryOwner` and `BufferLease` keep
  their API, leak reports and counters. Closing a member marks it closed. Its bytes are never
  reused inside the execution.
- **At the end of the execution**, in this order:
  1. the governor closes the execution arena (one handshake);
  2. it drops the chunks' Arrow references;
  3. it releases the accounting.
- **Safety stays deterministic.**
  - Before the end, a stale segment reads bytes that are still allocated and never reused, which
    the spec already accepts in "Saved segment while other authority remains".
  - After the end, a stale segment fails.
  - The arena always closes before the bytes are freed, so no segment is unscoped.
- **Exclusions keep today's arena per owner:**
  - the `CLIENT_RESULTS`, `PAGE_CACHE` and `DERIVED` governors (results that outlive the query,
    Arrow exports, page frames, rebuilt indexes);
  - buffers at or above a size threshold;
  - growing buffers after their first growth;
  - spillable operator state (change 138 on);
  - every allocation once the execution's closed-but-unreleased bytes reach a cap.
- **Fallbacks are counted and reported.** The cap answers 104.5 D1: transient and growing
  buffers cannot pin unbounded memory.
- **New metrics:**
  - region chunks;
  - region bytes;
  - closed-but-unreleased bytes and their high-water mark;
  - fallbacks by reason;
  - arena closes per execution.
- **Phase-gated delivery:**
  1. microbenchmarks;
  2. a prototype behind the mode, with the full ownership, race, leak and cancellation suites in
     every mode;
  3. an AWS A/B gate against HEAD in one session;
  4. only then the mode becomes the default for execution governors.

## Stale requirements in older specs must be updated in this change

Several archived and main-spec requirements describe today's one-arena-per-owner model as the
only one. This change MUST update every such requirement through a spec delta in the same change.
It must not leave stale text behind or rely on the mode silently overriding it. Known stale
requirements (task 6.1 searches for more):

| Spec | Requirement | Why it is stale | Delta |
|---|---|---|---|
| `common/vector-memory` | One owner and retainable lease model | "physical release occurs only after the final lease closes" — region members release at execution end | MODIFIED |
| `common/vector-memory` | Owner-level segment lifetime | "each owner SHALL create at most one segment scope … close at physical release" — region members share the execution scope | MODIFIED |
| `common/vector-memory` | Group membership, growth, and publication | "the replaced buffer is released at once" — inside a region it stays until execution end, bounded by the cap | MODIFIED |
| `common/vector-memory` | Memory and copy instrumentation | new region counters; arena creations and closes reconcile per execution | MODIFIED |
| `common/vector-memory` | Query governor under the database budget | bytes of closed region members stay reserved until execution end | MODIFIED |
| `common/vector-memory` | Checked-lifetime mode | "same results as the default mode"; mode agreement "in both modes" — there are three modes | MODIFIED |
| `common/vector-memory` | Grouped buffers under one owner | "owner-level segment lifetime unchanged"; saved member segment fails at group release "in either lifetime mode" — in a region it fails at execution end | MODIFIED |
| `processor/pipeline-runtime` | Per-execution allocation of a prepared statement | owners "counted by their segment scopes" — region members share one scope | MODIFIED |
| `common/vector-memory` | (new) Execution region lifetime mode; Region cap and fallbacks | — | ADDED |

Also: AGENTS.md "Owners and leases" (`MemoryOwner.close()` "defers physical release until the
last retained lease closes") and the `SegmentLifetimeMode` Javadoc. AGENTS.md is the maintainer's
working guide, so the change proposes that edit for approval rather than making it silently.
Archived designs (05, 15, 104.3, 104.5) stay as history.

## Non-goals

- Any change to kernels, storage decoders, codegen or the per-row access path (change 124.9).
- Reusing region chunks across executions (a possible follow-up only if the AWS gate shows
  remaining `munmap`/TLB cost).
- Changing the Arrow C Data export or result lifetime.
- Spilling.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `common/vector-memory` and `processor/pipeline-runtime`: the requirements in the table above.

## Impact

- **`common/memory`:** `MemoryOwner`, `BufferLease`, `MemoryGovernor`, `WorkerMemoryCredit`,
  `MemoryMetrics`, `SegmentLifetimeMode`, `ArrowSegments` (a slice factory under a given arena),
  and a new `ExecutionRegion`.
- **`main`:** the mode flag at `Connection.admitQuery`, and the execution profile and explain
  counters.
- **Tests:** the ownership, race, leak, pool, cancellation and allocation-budget suites in all
  three modes; `ExecutionOwnerBudgetTest`; new region tests.
- **Benchmark kit:** a session profile for the gate (task 5).
- No `support-matrix.json` entry changes status.
