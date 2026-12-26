# Proposal

Status: draft stub from change 301 (2026-12-26).

## Why

Change 301 narrowed the unqualified exports to model packages, but `storage` stays exported
whole: the storage SPI (`NodeTableSource`, `RelTableSource`, `NodeTableScan`, `RelTableScan`)
passes runtime objects that the engine builds and only the native provider understands.

- `IndexReadContext`: per-worker ART probe scratch; its frames are `ArtIndex.RangeFrame`s and
  `ArtIndex`, `HashIndex` and the rebuilt indexes call a dozen package-private methods on it.
  A source creates it (`newIndexReadContext`) but the processor holds it.
- `TemporalAdjacencyWindow`: built by the processor (`ScanRelTable`) and by `graph`
  (`TimeRespectingSearch`), then attached to the native temporal adjacency through
  package-private `attach`, `fallBack`, `adjacency` and `beginNode`.
- `SemiMask` and `ScanMetrics`: engine structures with many public members.

Moving them into an exported `storage.scan` package (tried in change 301) makes their internals
public members of the SPI model, which is wider, not narrower.

## What Changes

- Give the per-scan and per-probe state to the provider: small SPI interfaces (an index probe
  context with `truncated`, `metrics`, `reservedBytes`, `endWindow`, `close`; a temporal window
  created by the source from its bounds) that the native provider implements with today's classes,
  casting its own context as the other built-ins do.
- Move the remaining value types the storage SPI exchanges (`RelDirection`, `ColumnPredicate`,
  `ColumnPredicateSet`, `ScanRowFilter`, `StringRangePredicate`, the index descriptors,
  `PageRange`, `BoundCapture`, `TemporalAdjacencyBounds`) into an exported model package and turn
  `storage` into a qualified export.
- Keep hot paths monomorphic: one implementation per call site, measured with the scan JMH cases.

## Non-goals

- Changing scan semantics or the native provider's behaviour.
