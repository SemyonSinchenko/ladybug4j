# Design

## Context

See proposal.md, "Why". The state this design builds on:

- **Datasets.** LDBC SF0.1 is built and pinned. The SF1 manifest entry exists without an archive
  pin; the archive is 241,007,155 bytes (HTTP `content-length`, 2026-11-03). The temporal
  small, medium, and large databases build from the change 103 generator, with native baselines.
  The pinned `ladybugdb/lsqb-sf1` revision `8283a51` holds one prebuilt file, `lbdb/sf1.lbdb`
  (526,757,888 bytes, SHA-256 `84cd660c…`), and Parquet copies in a CSR layout.
- **Facts verified on 2026-11-03** (change 104.6 instance, released `lbug_cli v0.22.1`):
  - `sf1.lbdb`'s header reports storage version 47, so today's fetch refuses it.
  - At the tag, `Database` close runs a forced checkpoint unless the database is read-only
    (`forceCheckpointOnClose`, default true, `src/main/database.cpp:204`), and the header is
    rewritten with the current version. Older versions are read through version-gated
    deserialization.
  - Opening a copy read-write, running one `MATCH (n:Person) RETURN count(*)`, and closing left a
    version 49 file, 110,592 bytes larger, with no WAL or shadow file.
  - Two such conversions differ in 50 bytes, all in pages 128,507–128,508.
  - Native counts on the result: 11,000 Person, 3,809,607 Message, 452,586
    `Person_knows_Person`.
  - Ladybug4j opened the result and counted Person and Message, and a Message–Person–City
    two-hop join. A whole-table edge count failed with `LBJ-processor-count-rel-table`, as it
    should.
- **Runners.** The Java runner times `execute` plus the full Arrow drain. The native runner times
  `lbug_connection_execute` only; at the tag the result is complete when it returns. Neither
  runner can run concurrent clients.
- **Kit.** The change 104.6 session kit (`session.py`, `attribution.py`) places measured
  processes on one logical CPU per physical core and keeps core 0 for the controller. A
  `c7i.4xlarge` has 8 physical cores, so 7 can be measured.

## Goals / Non-Goals

**Goals:**
- One report that says, per query shape and data size:
  - the gap to native at 1 and at all workers;
  - the input size at which more workers pay off;
  - whether eager compilation beats the interpreter;
  - how much of the wall time is fixed per execution.
- One report that says how Ladybug4j and native behave as concurrent clients grow, and which
  per-query worker policy serves a loaded server best.
- Every number reproducible from committed scripts and pinned data.

**Non-Goals:**
- Choosing the adaptive policy itself; this change produces its inputs.
- Tuning anything that the measurements point at.
- Comparing numbers across the two instances.

## Decisions

### D1. Datasets and scales

Measured: LDBC SF0.1 and SF1, LSQB SF1 (converted), and temporal small, medium, and large.

- **SF1** is pinned by a one-off download of the archive. The existing build makes it, and its
  table counts are captured natively.
- **LDBC query texts stay identical across scales.** A query whose literals select nothing at SF1
  is reported with its zero row count, not edited. Per-scale literals were rejected because the
  queries would then differ between scales, and the scale comparison would compare different
  queries.
- **LSQB is converted, not rebuilt.**
  - Alternative: load the published Parquet with `lbug_cli`. Rejected for now: those files
    target the `icebug-disk` table format (change 47's manifest note), so they would need a new
    schema and COPY script, which is more surface than one pinned open-and-close.
  - The conversion is verified by version and native counts, because its bytes are not
    reproducible (Context).

### D2. LSQB queries

The nine LSQB queries are vendored from the LDBC `lsqb` repository. Its license is confirmed when
vendoring and recorded in the workload provenance. The queries are adapted only in labels and
relationship names, to the converted schema. Queries that need features Ladybug4j lacks
(OPTIONAL MATCH, change 143; negated patterns, change 145; whole-table edge counts) stay in the set
and are reported `unsupported`. The native results are captured with 1 and 4 threads, so the
cross-engine comparison has a fixed reference.

### D3. Load mode

- **One process per engine and mode.**
  - Java: one fresh JVM opens the database once, with `n` client threads, each with its own
    connection and prepared statements.
  - Native: one worker process with `n` Python threads, each with its own native connection.
    `ctypes` releases the interpreter lock during foreign calls, so native executions overlap.
- **The client order is shared.** It comes from a seeded generator defined once, with committed
  test vectors that both runners reproduce. Then the Java and native runs issue the same query
  sequence per client.
- **Latencies go into per-client primitive arrays**, bounded by the measurement time, and are
  merged after the clients stop. No histogram library is added. The JDK and a sort suffice.
- **Verification.** Every execution is verified, as in measurement mode. The native clients
  verify under the interpreter lock, which serializes that part. Their verification time per
  client is recorded, and a native throughput is labelled harness-bound when verification exceeds
  5 % of a client's time.

Alternative: a separate load-generator tool. Rejected because the runners already own query
files, checksums, documents, and CPU placement.

### D4. Two instances, two phases

Both instances run phases 0–2 (build, datasets, calibration 1), their own phase, and a closing
calibration. Each instance's numbers are compared only with each other. Both instances are
`c7i.8xlarge` (16 physical cores, so up to 15 measured). The maintainer orders them.

- **Instance A, phase 13, scale map.** Measurement mode, one fork, at least 10 s of warm-up, 30
  measured runs or 60 s:
  - LDBC SF0.1 and SF1 (30 queries), LSQB SF1, and temporal medium and large;
  - native at 1, 2, 4, and 8 threads;
  - Ladybug4j interpreted at 1, 2, 4, and 8 workers, and eager at 1 and 8;
  - then the change 104.6 attribution over SF1 and LSQB (q01, q03, q08, q09, and the supported
    LSQB queries) in its four settings, with an added 8-worker setting.

  Placement adds "eight": one logical CPU each of physical cores 1–8. The budget is 8 hours. If
  it runs short, temporal large drops first, then the eager settings, then the 2-worker settings.
- **Instance B, phase 14, server view.** Load mode on LDBC SF1:
  - three mixes: interactive (the 30 LDBC queries), analytic (the supported LSQB queries), and
    both;
  - 1, 2, 4, 8, and 16 clients;
  - three per-query worker policies (1, 4, and 15 workers, mirrored by native threads);
  - 30 s of warm-up and 60 s of measurement per cell, on cores 1–15;
  - about 2.5 hours.

  A query that runs longer than 60 s natively at SF1 leaves the mixes and is reported.

### D5. What each table informs

| Table | Informs |
|---|---|
| Worker crossover by input size and query shape | a worker-count policy, adaptive or fixed |
| Eager against interpreted per scale | change 107's tiering threshold |
| Fixed against growing parts per scale | whether startup and teardown work is worth a change |
| Bench wall against query-event wall (drain after production) | result shape: materialized or streamed |
| Throughput and p99 per policy and client count | the server's per-query worker policy |
| Gap to native per scale and under load | the parity gate (change 148) and the project's positioning |

### D6. Validity rules and the gate

- **Calibrations.** A number is used only from a stable session, under the noise rule.
- **Correctness.** A query whose Ladybug4j checksum differs from native's at the same scale is
  excluded from every table and reported as a defect. A mismatch in the 30 LDBC queries at SF1
  stops the phase for the maintainer.
- **No performance pass/fail threshold.** The gate is the maintainer's decision from the report,
  recorded with its date.

## Risks / Trade-offs

- [The native runner times only the execute call; Ladybug4j also drains through Arrow] → The scale
  map reports Ladybug4j's query-event wall (to the end of production) next to its bench wall, and
  states the asymmetry in every gap figure.
- [Interpreter-lock serialization understates native throughput] → Verification time per client
  is recorded and harness-bound numbers are labelled (D3). The mixes return small results
  (counts and short row lists).
- [LSQB queries can take seconds to minutes per execution] → They run under the fork timeout and a
  60 s measurement cap. Over-long ones leave the load mixes (D4).
- [The SF1 build and the conversion add session time] → They run in phase 1 under its bound and are
  verified by counts. Phase 1 alone is restartable.
- [A pinned conversion widens "Prebuilt database acceptance"] → Only a manifest-pinned source
  version converts, only with the pinned `lbug_cli`, and only into the git-ignored build cache.
  Ladybug4j itself still never writes a database.
- [Two instances drift differently] → Neither instance's numbers are compared with the other's.
  Each phase compares only within its instance and session.

## Open Questions

- Whether LDBC SF10 joins a later session. It is out of this change (proposal, "Non-goals").
