# Proposal

Draft stub (2026-12-26, from change 310 D3); the maintainer places it in the order table.

Depends on: 310-retry-denied-index-rebuilds.

## Why

Change 310 retries a denied index rebuild at prepare time once the back-off passed and the index
store's pool has "the bytes the last attempt was denied" free. Those are the requested bytes of the
one reservation that failed (a builder array or its growth step), not the bytes of the whole rebuild:
the partial rebuild released its earlier reservations, so the gate usually passes again while the
whole rebuild still does not fit. The retry then runs a full rebuild scan during prepare and is
denied again (pinned by `IndexEvictionTest.aRetryDeniedAgainStartsANewBackOff`). The back-off bounds
that to one wasted scan per index per second, which is still prepare latency spent for nothing.

## What Changes (to decide)

- Record the whole attempt's bytes at the denial: the bytes the rebuild held plus the denied request,
  or the descriptor's rebuild estimate when it is larger, and gate the retry on them.
- Decide whether idle rebuilt indexes of the same store count as free (the rebuild path evicts them
  before its own retry).
- Measure on the index fixture and a benchmark-small scenario how often a gated retry is denied again
  before and after.

## Capabilities

### Modified Capabilities
- `storage/derived-structures`: requirement "Retry of denied rebuilds at prepare time".

## Impact

`storage` (`IndexRebuilder`, `IndexRebuildDeniedException`, `IndexSlot`).
