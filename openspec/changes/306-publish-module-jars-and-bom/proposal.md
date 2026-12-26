# Proposal

Depends on: 014-add-public-api-and-jpms-modules.

Status: draft stub from change 014 (2026-12-25), which deferred its design D5.

## Why

Change 014 gave every project a `module-info` and proved the per-module jars on the module path (`:main:modulePathSmoke`), but the build publishes nothing: there is no `maven-publish` or `java-platform` configuration, so the jars exist only as build outputs. 014 D5 recommended publishing them with a BOM so a host that already ships Arrow and Jackson (Spark executors) avoids the about 4.3 MB of duplicates in the fat jar. Without a consumer that needs a repository artifact yet, 014 did not add publication ceremony.

Evidence from 014:
- `arrow-vector` 19.0.0's module descriptor requires `org.apache.commons.codec` and `com.fasterxml.jackson.datatype.jsr310`, which the build excludes from every configuration (`LadybugJvmPlugin`). A published POM must decide whether to keep those exclusions (class-path consumers) or let module-path consumers resolve them; the module-path smoke adds them back to its module path only.
- The fat jar strips `module-info`; per-module jars keep it.

## What Changes

- `maven-publish` for every runtime project, with the module jar, sources and POM.
- A `bom` project (`java-platform`) pinning the project modules and the Arrow, Jackson and ANTLR versions.
- A publication check that resolves the BOM in a scratch build and boots the module path from the published coordinates.

## Non-goals

- A public repository release; signing; version scheme beyond 0.0.0.x.
