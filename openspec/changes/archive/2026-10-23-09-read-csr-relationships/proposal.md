# Proposal

## Why

Ladybug’s graph advantage comes from directional CSR adjacency, dense internal IDs, and packed multi-parent expansion. Replacing native relationships with generic joins or flat Arrow rows would invalidate the intended architecture and benchmark.

## What Changes

- Implement native-shaped relationship table/group, CSR node group/chunk, direction, offset/length column, neighbor column, relationship column, scan state, and extend state contracts.
- Read version-47 directional CSR metadata/pages for all LDBC relationship types. Validate bound table, neighbor table, direction, monotonic offsets, lengths, aligned property counts, page ranges, and visibility before scanning.
- Implement one-hop extend from selected bound internal IDs using direct node-group arithmetic and contiguous adjacency ranges.
- Pack children from multiple active parents into one output vector and publish parent selection plus monotonic prefix offsets. Preserve cursor state when a high-degree list spans output batches.
- Decode neighbor IDs first, apply visibility and optional neighbor semi masks, and decode only projected relationship properties for survivors. The benchmark projects no relationship properties, but contracts remain available.
- Preserve flat/unflat groups and parent multiplicity. Parent expressions may remain in the parent domain; flattening is an explicit operator and metric.
- Support both persisted directions and self-relationships. If a requested direction is absent, fail/choose an explicit planner alternative rather than silently scanning a fabricated reverse relation.
- Implement degree/count helpers from CSR lengths only when visibility and predicate rules prove equivalence.
- Test empty/mixed/high-degree lists, both directions, self edges, parent selection forms, masks, visibility, exact/tail capacities, batch-spanning lists, corruption, cancellation, and flattened equivalence to a row reference.
- Leave recursive/path semantics, mutable CSR, relationship writes, checkpoint merge, and unsupported property codecs as native-shaped placeholders.

Acceptance requires all benchmark one-hop expansions and composed multi-hop paths to produce native-equivalent rows while retaining packed parent/child representation until an explicit consumer requires flattening.

## Capabilities

### New Capabilities
- `storage/native-csr-scan`: Validated directional CSR reads and packed factorized graph expansion over native relationship storage.

### Modified Capabilities
None.

## Impact

Implements the graph storage and physical extend foundation used by planning, SIP, specialized counts, and all LDBC relationship patterns.
