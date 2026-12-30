# Proposal: Run the engine inside a foreign JVM host

Status: draft stub, from the maintainer's research request on a Neo4j Community analytical plugin (2026-12-30): a separate GPLv3 project that keeps Neo4j's topology as an in-memory CSR inside the Neo4j JVM and reads properties lazily from Neo4j's store through a ladybug4j storage provider. No Neo4j code reaches this repository; every change below is generic and must be used by a built-in. Not implemented; unplaced.

## Why

A Neo4j plugin runs the engine inside Neo4j's JVM, on its classpath, next to Neo4j's heap and page
cache. Today:

- The build targets JDK 25; codegen uses `java.lang.classfile` (final in JDK 24), FFM and the
  incubating Vector API, so the host must run JDK 25 with `--add-modules jdk.incubator.vector`,
  `--enable-native-access` and the `java.nio` opens (verify which Neo4j releases run on JDK 25).
- Plugins load on the classpath (unnamed module); the fat jar works there, but nothing tests the
  engine as a library in a host with its own copies of shared dependencies (`antlr4-runtime`
  4.13.2 may clash with Neo4j's ANTLR parser).
- `StorageContext.derivedMemory` is limited to the per-query limit; a provider's whole-graph
  topology needs a database-level budget sized next to the host's own memory.
- Cancellation and thread count come only from our own options; a host needs to cancel a query
  from its transaction termination and to cap workers.

## What Changes (candidate)

1. A classpath-mode test that embeds the engine in a plain host JVM (no module path), with
   explicit provider registration and codegen on, plus a documented relocation recipe for
   `antlr4-runtime` and `flatbuffers`.
2. A database-level `DERIVED` budget for provider-built structures, separate from the per-query
   limit, with its own option and accounting.
3. A host cancellation hook and a worker cap on database options.
4. Startup check that names missing JVM flags in a user-facing error.

## Scope

`main`, `common` (memory), `storage` (SPI), build (test), docs only if the maintainer asks.
