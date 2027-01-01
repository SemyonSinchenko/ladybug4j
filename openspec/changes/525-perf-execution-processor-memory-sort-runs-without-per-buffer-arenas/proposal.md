# Proposal: Sort runs without per-buffer arenas

Status: draft stub, from change 436 (2027-01-01); not implemented; unplaced.

## Why

With a spill directory, the sort's open runs live in spillable scopes (`MemoryScope.markSpillable`),
so every buffer has its own arena. The LSD radix sort then pays a memory-session liveness check per
access that C2 does not hoist: on LDBC SF0.1, a top-k over 1.6 M rows with a skip of half of them
(change 436's so1) spent 405 JFR samples in `MemorySessionImpl.checkValidStateRaw` under
`RunSort.radixSort`, against 91 when the same run lived in the execution region. With room to
spare, so1 ran 1,192 ms with spilling configured against 454 ms for the in-memory top-k, and so2
797 against 350 ms (AWS c7i.4xlarge, 4 launches; measurements "436"). The full sort pays the same
cost whenever a spill directory is configured.

Spill-unit scopes (`markSpillUnit`) for the runs removed most of it unpressured (sink pipeline
992 against 917 ms on the laptop) but made so1 at a 128 MiB limit 2.3x slower: grown buffers
stay reserved until the unit closes, so the sort sealed and spilled more (54 stolen runs, 283 MB
read back).

## What Changes (candidate)

- Measure which accesses carry the check (records, radix scratch, payload columns) and whether
  one session for the run's fixed-width buffers, with growth returning the old buffer at once,
  keeps both the unpressured and the pressured cells.
- Alternatively keep the open run in the region until the consumer is first asked to seal, if the
  region can return those bytes at the seal.
- Gate: change 436's so1, so2 and so1-as-full-sort cells at 4 GiB, 256 MiB and 128 MiB, and the
  spill tests; LDBC, BI and custom sorts without a spill directory unchanged.

## Impact

`processor` sort (`OrderBySink`, `SortRun`, `RunSort`), `common` memory scopes.
