# Proposal: Page cache starved by slow result consumers

Status: draft stub, from the gates of drafts 496 and 497 (2027-01-01); not implemented; unplaced.

## Why

`DatabasePageCacheTest.concurrentQueriesReturnTheirSequentialResultsUnderASmallPageCache` failed in
three full `check`/`slowCheck` runs on the maintainer's laptop dev container while other containers
loaded the host (2026-12-31 during 493, twice on 2027-01-01), and passed each time alone:

```
LBJ-processor-memory-limit: operator 0 of pipeline 0 failed: MemoryLimitExceededException:
page cache of 0 frames (0 bytes) is exhausted: 0 pinned frame(s) and no further block admitted
by PAGE_CACHE while page 530 is requested
```

It also fails on an idle AWS host (16 vCPUs, the gate of changes 512-515, 2027-01-01): once in
`slowCheck`, then twice more when rerun alone right after the gate, with the same message (page 605),
and then passed three times in a row; the pre-514 tree passed both of its two runs alone. So host load
is not required; the failure is timing-dependent.

The test sizes the budget so that, "whatever the consumers' speed", every execution's minimum and
its in-flight result batches fit and four blocks remain for page pins. Under load the page cache
still got no block, so either the budget arithmetic misses a holder (batches queued by another
connection, derived structures, a retained epoch) or admission for page pins does not wait with its
finite timeout for result batches to drain. A real client with slow consumers would see the same
failure.

## What Changes (candidate)

- Reproduce by slowing the consumers in the test (sleep between `next()` calls) and record the
  budget holders at the failure from `memoryStatus()`.
- Fix the missing holder in the test's arithmetic, or let page-cache admission wait, bounded, for
  result-stream bytes to return before failing.

## Capabilities

### Modified Capabilities
- `runtime/memory-manager` (page-cache admission under result backpressure), if the engine is at fault

## Impact

`common` memory, page cache, `main` result streams; the test.
