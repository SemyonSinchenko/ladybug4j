# Ladybug4j

A fast, OLAP-focused, read-only graph query engine and library that aims to be pluggable in every way, from storage to planner. Implements openCypher (Kuzu/Ladybug style).

The engine itself is 100% Java: no `sun.misc.Unsafe`, no `JNI`, no `FFI`, no native code. It can also be used embedded from Python via a CLI/TUI/SDK, which runs the JVM in-process with `JPype` and transfers data through `pyarrow` with zero copy.

> [!WARNING]
> The project is at a very early stage of development.

> [!NOTE]
> The project is 100% vibe-coded. Don't get me wrong: this is not a business, and I'm not selling anything. This is a test of an idea I always wanted to try, but the amount of work kept stopping me. I physically cannot write and maintain all 100k lines of this Java code by myself. The next section highlights the original ideas (at least, I consider them original), but keep in mind that the implementation was done by AI, and its correctness relies solely on testing, including checking query results against Neo4j as the reference Cypher implementation.

## Why another graph query engine, and why Java? What is "unique" about this project?

Adaptive execution over a columnar data layout. That was the main idea. Most new graph databases and query engines implement the vectorized execution model. I was interested in how far I could go for graph queries with a runtime-adaptive, data-driven model, where vectorized execution coexists with fused kernels and SIMD kernels compiled per query.

This design makes Java an obvious choice, because the JVM provides runtime bytecode generation (the `ClassFile` API), tiered JIT compilation (`C1`, `C2`), and access to JIT metrics (like whether something is already hot or still warming up). Adaptive here means that we always start with vectorized, batch-at-a-time execution. At the same time, we start warming up multiple competing flavors of generated and compiled kernels and stages in the shadows. The engine can then switch the execution model dynamically at a morsel boundary.

The plan itself is adaptive too, similar in spirit to Spark's AQE: the engine can rewrite the rest of the plan based on statistics from the data it has already processed. For example:

- If a subquery turns out to return a single row, the plan is split into two queries, and the result of the first one is passed to the second as a parameter.
- If a filter turns out to filter almost nothing, it can be moved, or dropped entirely when a later join guarantees the same rows are eliminated anyway.

etc.

## Is it fast?

Yes, it is quite fast. In [my own benchmark](https://semyonsinchenko.github.io/ladybug4j-benchmark/), it is top-1 or top-2 on analytical queries on a warm JVM (sometimes `DuckDB` / `DuckPGQ` is ahead, sometimes `ladybug4j` is). You can find the details on the benchmark website, including per-query and per-SF breakdowns.

## Supported storage formats

- [Ladybug](https://ladybugdb.com/) `v49`

## Requirements

- Linux x86-64
- JDK 25

## Licensing

You can do whatever you want with this code under the terms of the "DO WHAT THE FUCK YOU WANT TO PUBLIC LICENSE". If you want a boring enterprise license approved by the legal department of your boring corporation, you can choose Apache-2.0 instead.
