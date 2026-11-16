# Proposal

Depends on: 129-cut-per-bound-node-extend-cost (its attribution and the accepted gate).

## Why

Change 129's second profile of HEAD (design, "Gate runs") names page pinning as the largest
remaining cost of a one-row extend batch, about 10 % of `d0001-filter-10` and `d0001-sum` at
one worker. The extend returns every page pin at the end of each bound batch, in `init` and
again in `next`, and pins the same CSR header, neighbour and property pages again for the next
bound node, each time through a buffer-manager compare-and-set. Consecutive bound nodes of a
morsel almost always read the same pages. Native `v0.22.1` reads pages optimistically, without
pins.

The `storage/page-access` requirement "Page reuse within a scan window" defines a window as "one
morsel or expansion batch", and "Pinned pages are read-only borrowed storage" forbids keeping a
pin beyond its window. That makes each one-row expansion batch its own window. The maintainer
authorized this change on 2026-11-15, as change 129's option 1.

## What Changes

- **A CSR expansion's scan window spans consecutive bound batches:** the extend keeps its pins
  across consecutive bound batches that read one CSR node group, at most 64 of them. It returns
  every pin when a bound batch leaves that node group, after the 64th batch, on any failure, and
  on close. The pin capacity of a scan (64 pages, with locally unpinned pages given up first
  when full) is unchanged.
- **Spec delta to `storage/page-access`:** the window definition covers this expansion window.
- **Gate (at most one hour):** the fan-out ladder at 1 and 4 workers, typed extend shapes, LDBC
  SF0.1 at 1 and 4 workers, the 129 tree against HEAD; plus the small-page-cache and eviction
  tests in `check`.

## Non-goals

- Pinless optimistic reads (a different page-access model); node scans, whose batch is already a
  morsel window.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `storage/page-access`: an expansion window spans consecutive bound batches of one CSR node
  group.

## Impact

- `storage` (`RelTableScanState`), the kit's gate profile.
