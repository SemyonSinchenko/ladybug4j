# Proposal

## Why

The first project decision is based on real end-to-end behavior, not isolated kernels. The benchmark must compare the same database/query semantics through Java and native shells, expose index fallback and compilation costs, and invalidate any measurement whose result is wrong.

## What Changes

- Consume the stage-01 pinned 30-query workload and provenance without changing query text. Verify its checksums and record any benchmark-only build/configuration changes separately; a query change requires an earlier reviewed workload update.
- Build the SF1 database with native Ladybug tag `v0.21.1`, close/checkpoint it, verify no pending WAL/shadow artifact, hash the input, and use that exact file family for both systems.
- Define two disclosed configurations when native ART loading is incomplete: (A) all 30 queries on a database generated without optional secondary ART indexes, providing equivalent secondary-index opportunities while still disclosing any primary-index mode difference; (B) canonical indexed configuration, reporting each Java index as `NATIVE`, `REBUILT`, or `SCAN`. The ultimate target is the full canonical indexed suite.
- Implement a Python harness that drives the native Ladybug shell and Java shell through equivalent read-only machine protocols, consumes complete results, verifies canonical results before accepting timing, and saves raw JSON. Canonicalization sorts rows only when query semantics leave result order unspecified; for non-total ordering combined with `LIMIT`, fixtures must avoid boundary ties or the comparer must accept the proven set of semantically valid tied results rather than requiring one arbitrary hash.
- Warm protocol: for each query and each configuration (`native`, Java scalar, Java generated), start one fresh process, open the database, issue two unmeasured warmup commands, then issue exactly five measured commands in that same process. This prevents query order, rebuilt indexes, prepared plans, or code-cache state from contaminating another query/configuration. Record each command’s wall time, RSS after open, and maximum RSS observed during that query process; report index-build and compilation time/memory separately from measured steady-state commands.
- Cold protocol: for each query and configuration run exactly five fresh processes, each opening the database, executing once, producing/validating the result, and exiting. Do not drop Linux filesystem caches; label results process-cold, not storage-cold. Opening, index rebuild, and compilation are inside the cold measurement and are also broken out where instrumentation permits.
- Disable progress/stats noise in both shells and document whether result serialization is inside the timed boundary; use the same choice for both. Pin worker/thread counts, CPU affinity policy, memory limits, JVM flags (including heap size, GC, and any CDS/AOT cache), native build mode, and environment. Report RSS split into anonymous and file-backed memory, plus Java heap, governor-tracked native bytes, and metaspace/code cache, so JVM sizing is not mistaken for engine footprint.
- Report raw samples plus median/min/max/mean, peak RSS, startup/open/compile timing where available, index mode/rebuild cost, bytes read/decompressed/copied, expanded/flattened rows, SIMD/scalar/ASCII rows, cache hit, and generated source/compile time.
- Include interpreted scalar Java, generated Java, and native Ladybug comparisons where practical. JMH is added only to diagnose a demonstrated kernel bottleneck and is not required for completion.
- Add soak checks for repeated prepared queries, code-cache churn, result close, cancellation, and bounded heap/native/class-loader memory.
- Produce scripts, manifests, raw data, environment details, correctness report, compatibility levels, limitations, and a concise recommendation to continue, revise named stages, or stop. Do not hide unsupported paths or call rebuilt indexes binary-compatible.

Acceptance requires independently reproducible warm and process-cold results for all 30 correct queries, peak RSS for both systems, and an explicit evidence-based project recommendation.

## Capabilities

### New Capabilities
- `benchmark/ldbc-evaluation`: Correctness-gated full-workload native comparison covering warm/cold wall time, peak RSS, index mode, codegen, and memory behavior.

### Modified Capabilities
None.

## Impact

Adds the final benchmark execution harness, reports, and go/no-go evidence over the stage-01 workload artifacts. It is the terminal acceptance change for the initial implementation while leaving broader Ladybug contracts available for future work.
