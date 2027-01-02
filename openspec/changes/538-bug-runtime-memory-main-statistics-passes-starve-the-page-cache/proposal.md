# Proposal: Statistics passes under a full budget starve the page cache

Status: draft stub, from change 492 (2027-01-02); not implemented; unplaced; mechanism not
attributed.

## Why

Change 492 turned `DegreeMomentEstimates` and `ClosureSampleEstimates` on by default; their
statistics passes (degree moments from CSR headers, cycle samples) run at a table's first prepare.
The Python TUI tests that hold the whole memory budget with an `EXECUTION` holder and then run
`MATCH (b:bulk) RETURN b.id` over the CSR fixture (`python/tests/_blocking.py`, 64 MiB budget)
expect the query to wait for the budget and finish once the holder releases it. With the two rules
on, the query fails 0.46 s after it starts, before the release:

    LBJ-processor-memory-limit: operator 0 of pipeline 0 failed: MemoryLimitExceededException:
    page cache of 0 frames (0 bytes) is exhausted: 0 pinned frame(s) and no further block
    admitted by PAGE_CACHE while page 555 is requested

With the rules switched off the same test passes, and a plain `Connection.execute` of the query
under the same full budget, released after one second, returns all 131,080 rows with the rules on.
Change 492 leaves a statistics pass that memory denies out of the statement rather than failing it,
and switches the two rules off in that test helper. What leaves the page cache at 0 frames was not
attributed: the `DERIVED` reservation of a pass is denied without eviction (an evictable pool), so
the candidates are the pass's own page reads through the page cache under the full budget, or the
order of the TUI's side work.

The failure is the one draft `531-bug-runtime-memory-storage-page-cache-starved-by-retained-results`
describes (evictions emptied the page cache, and an evictable pool's reservation is denied at once),
with the budget held by an `EXECUTION` holder instead of retained result bytes; one decision on
"Evictable pools are capped and never wait" may settle both.

## What Changes (candidate)

1. Reproduce in Java with the budget held by an `EXECUTION` holder and trace page-cache frames
   across the first prepare with and without the two rules.
2. If the statistics passes drop the frames the query needs: keep a pass's page reads from
   releasing frames it did not load, or skip the passes when the page cache cannot admit a block,
   as a denied pass already is.
3. Remove the opt-out from `python/tests/_blocking.py` and keep the TUI tests green.

## Capabilities

### Modified Capabilities
- `storage/derived-structures` (planner statistics lifetime), possibly `storage` page access

## Impact

`main` (`PlannerStatisticsCollector`), `storage` page cache.
