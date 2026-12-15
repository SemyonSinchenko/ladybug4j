# Proposal

Depends on: 017-add-storage-provider-spi, 018-add-function-spi, 020-add-extension-types-and-arrow-breadth.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

Maintainer decision 3 names spatial (GeoArrow) graphs as part of the Arrow and Parquet type
breadth. Spatial predicates on node and edge properties are a natural shape for the engine's
strengths: they are per-value predicates, so they can be fused into scans and extends, and they
benefit from range pruning.

There is no Ladybug4j measurement behind this change; the evidence is the maintainer's goal and
the mechanisms it reuses:

- Owned extend predicates with a generated kernel are kept for predicate-heavy extends (change
  135.16: eager/interpreted 0.82 on temporal medium, AWS, 1 worker, 2 forks).
- Zone maps already prune node and relationship chunks; a bounding box is a two-dimensional range.
- The EXTENSION type of 020 and the function SPI of 018 carry the type and the functions.
- Any geometry dependency competes with the jar budget (12.7 MB against 13 MiB on 2026-12-10).

## What Changes

- GEOMETRY as WKB bytes over a closed physical type, exported and imported as the GeoArrow
  extension type (`geoarrow.wkb`); the design decides which geometry kinds and coordinate systems.
- `ST_*` constructors, accessors and predicates (intersects, contains, distance within) as kernel
  definitions, fusable where the definition shape allows.
- Bounding-box zone maps as a provider capability, used by scans and extends.
- Spatial predicates owned by extends like other error-free conjuncts.
- A small spatial-graph workload for the benchmark matrix (005), with a pinned generator.
- The design chooses between a pinned pure-Java geometry library and a small own implementation,
  against the jar budget.

## Non-goals

- Spatial indexes beyond zone maps; topology operations beyond the chosen predicate set.

## Capabilities

### New Capabilities
- To be decided in the design: a `function/spatial` capability, or requirements in `common/type-system`
  and `function/registry`.

### Modified Capabilities
- `common/type-system`, `main/arrow-export`: GEOMETRY and GeoArrow.
- `storage/provider-contract`: bounding-box zone maps.
- `benchmark/workloads`: the spatial-graph workload.

## Impact

`common`, `function`, `storage`, `main` (export), `benchmark`, `python` (GeoArrow through the bridge).
