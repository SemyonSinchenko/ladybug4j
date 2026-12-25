# Proposal

Status: draft stub split from change 015 on 2026-12-25. The maintainer decides first whether
Arrow Java may leave the core: it conflicts with the AGENTS.md rule "Arrow-owned memory is the
initial execution mode".

## Why

`arrow-c-data` ships JNI libraries for five platforms, loaded by `ArrowExport` on the Python export
path. Arrow, Jackson and SLF4J are about 4.3 MB of the 12.7 MB fat jar; Jackson is there only
because Arrow's `Schema` builds an `ObjectMapper`, and it pulls `java.desktop`, `java.sql` and
`java.xml` into a jlink image. Result-stream backpressure is untested: the "one cap per kept batch"
region amplification and Arrow `get_next` backpressure (135.20 D5, D7).

## What Changes

- An Arrow C Data producer written directly through FFM (no JNI), if feasible.
- Arrow Java and Jackson out of the core, behind an optional Arrow adapter module.
- Result-stream backpressure designed and tested with the producer.

## Capabilities

### Modified Capabilities
- `main/arrow-export`: pure-FFM C Data producer.
- `main/client-session`: the JNI extraction requirement goes if the producer lands.
- `project/build`: core-jar budget.

## Impact

`main` (`ArrowExport`, `ClientSession`), `common` (Arrow use), `runtime-dependencies.json`.
