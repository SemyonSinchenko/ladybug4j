# Proposal

Draft stub from change 105 (2026-12-24); the maintainer places it in the order table.

Depends on: 105-decode-short-csr-runs-cheaply (design D4, D5).

## Why

Random short CSR runs (time-respecting steps, sparse headers, one-row extends) pin one page per run and read it
through that frame's `MemorySegment` view, one heap object per cache frame. With a cache of hundreds of thousands
of frames those objects do not stay in the CPU caches, so the first read of a view per run misses. In the 105
profile of temporal `medium` c02 (laptop, interpreted, 1 worker, JFR with `-XX:+DebugNonSafepoints`, one fork,
indicative), after 105's pin-entry change: `Codecs$IntegerBitpacking.checkedFirstBit` 5.6 % self (the view's size
field), `BufferManager.view` 3.0 % (the block's view array), plus part of `checkBounds` (2.3 %) and the scope check
(2.9 %). The page bytes' own miss (`unpack`, 21 %) is not in this bound.

## What Changes

- Candidate: decoders read a page as the byte range `[base, base + PAGE_SIZE)` of its 64-frame block segment, so a
  run touches one view object per block. Every codec method gains a page base, and every read is checked against
  the page's end explicitly instead of by the view's bounds.
- This changes the page-cache requirement "Pinned pages are read-only borrowed storage" (a read-only bounded view
  of exactly one page): the bound becomes a checked range inside a read-only block view. It needs the maintainer's
  agreement before implementation, and fuzzed decoder tests that a value next to a page end never reads the
  neighbouring frame.
- Gate: temporal `medium` c02-c05, LDBC SF1 ic13 and LSQB SF1 q4 at 1 and 4 workers against the tree before, noise
  twin.

## Impact

`storage` (`Codec`, `Codecs`, `Column`, `PagePins`, `BufferManager`), page-cache spec.
