# Design

## Context

Change 135.5, design D1: `q03h` (the q03 shape with SF0.1 post 32484), async-profiler `cpu` with
1 worker. Worker setup is 35 % of the worker thread, and zeroing is 18 % (region slices zeroed at
hand-out, scratch zeroing, validity resets). About 46 owners per execution, most of them plan-shaped
worker buffers.

## Decisions

### D1. What is retained, and the key

Per pipeline worker, the worker's result sets and vectors, its operator local states, and their
scratch (decode, selection, lookup, row-buffer first group) are retained. The key is the
statement's plan identity, the worker index, and the stage bindings in force. The cache holds at
most one state set per worker of the newest plan.

- An execution takes a worker's set atomically, and returns it only after a normal end. A
  concurrent execution of the same statement, if the API allows one, finds the set taken and
  builds its own; it never shares.
- Retention is skipped for any operator that has no reset yet. Such an operator is rebuilt as
  today, so coverage can grow operator by operator.

### D2. Ownership and memory

Retained buffers cannot be execution-region members, because the region's memory is released when
the execution ends. A retained worker allocates the members it keeps as statement owners from the
start. Using region slices and copying them out at the end is the rejected alternative: it adds a
copy and keeps the region-close cost.

The owners hold the `DERIVED` pool. That pool is evictable, capped by its share and never waits,
and the memory manager asks its consumers to release unpinned memory before an `EXECUTION` or
`CLIENT_RESULTS` reservation waits. Each statement's cache is one registered consumer:

- an idle retained set is unpinned and evictable;
- a set an execution has taken reports itself pinned until it is returned;
- a reservation that does not fit the pool's share skips retention, so the execution builds its
  state per execution as today;
- the bytes are released when the statement, its connection or the database closes, and when a
  replan or a binding change makes the cache stale.

A new pool would need a new share in the human-owned `Limits` contract. That is a contract change
for the maintainer, so `DERIVED` is used instead.

A retained set holds no page pin, storage frame, snapshot, transaction or result lease. Those stay
per execution and are released at its end as today. The leak check at scope close covers this.

### D3. Reset contract

Each operator's local state that takes part implements one reset to its fresh logical state, with
these rules:

- Nothing an execution can observe may depend on the previous execution: counts, cursors, morsel
  claims, selections, the flags that let a writer assume zeros, parameter-bound constants, and
  semi-mask contents.
- A buffer that a fresh state would see zeroed is zeroed only over the range the previous execution
  wrote, and only when the next execution reads before it writes.
- Every reset gets a differential test: the same pipeline run fresh and reused over executions with
  different parameters and inputs gives the same results, errors and error order.

### D4. Gate

AWS, same session, HEAD against the change, under change 135.5.1's measurement:

- `q03h` and the change 135.5 attribution set at SF0.1 and SF1, 1 worker;
- LDBC SF0.1 and SF1 at 1 and 4 workers;
- per-execution owners, heap and context switches.

Accepted when `q03h` and q03 at SF1 improve beyond the noise rule, owners per execution of a
retained plan fall to the per-execution part, and nothing regresses beyond the noise rule. A memory
pressure test shows that retained state is reclaimed before any query waits.
