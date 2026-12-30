# Proposal: Add zoned and nanosecond temporal values and points

Status: draft stub, from the maintainer's research request on a Neo4j Community analytical plugin (2026-12-30): a separate GPLv3 project that keeps Neo4j's topology as an in-memory CSR inside the Neo4j JVM and reads properties lazily from Neo4j's store through a ladybug4j storage provider. No Neo4j code reaches this repository; every change below is generic and must be used by a built-in. Not implemented; unplaced.

Depends on: 333-add-extension-types-and-arrow-breadth, 334-add-spatial-types-and-functions.

## Why

Neo4j property values the engine cannot represent today: `DateTime` with a named zone (region ID,
not only an offset), `Time` with an offset, `LocalTime`, nanosecond precision (the engine keeps
microseconds for `TIMESTAMP`), `Duration` as months, days, seconds and nanoseconds (`INTERVAL`
keeps microseconds), 2D/3D `Point` with an SRID (334 plans WKB geometry, a different shape), and
`byte[]`. The same types appear in Arrow (timestamp[ns, tz], time64, duration, month_day_nano)
and Parquet, so they are not Neo4j-only.

## What Changes (candidate)

1. Decide per type: a new logical type (contract edit by the maintainer), an EXTENSION type of
   333, or a documented refusal.
2. Arithmetic, comparison, casts and Arrow export for the chosen types, with the kernel contract
   as the single definition.
3. Point as a fixed struct (x, y[, z], srid) with distance, unless 334's design covers it.

## Scope

`common` (types), `function` (temporal, spatial), `main` (Arrow export), `bolt` (PackStream
structs).
