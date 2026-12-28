# Proposal: Fuzz through Bolt with graphfuzz

Status: draft stub (2026-12-28, maintainer request); research change, scope to be designed. Runs a
few bounded fuzzing sessions and turns what they find into tests and follow-up changes.

## Why

Semantic coverage is pinned by unit tests, a binder corpus, the LDBC/LSQB/FinBench suites and small
seeded differentials, all written by the people who wrote the engine. A generator that writes
queries we did not think of finds what those miss: wrong rows, wrong nulls, crashes, unexpected
`UNIMPLEMENTED` gaps, and queries far slower than native or than the previous tree.

[graphfuzz](https://github.com/rahul-iyer/graphfuzz) (Rust, Apache-2.0 or MIT, 17 commits as of
2026-12-28) is a differential and metamorphic fuzzer for GQL and Cypher engines. It generates typed
queries from one AST and renders them per dialect (GQL, Cypher 25, openCypher). It checks them
against a reference engine (Neo4j by default) and against ground truth it computes from the data it
wrote. It also uses about 40 metamorphic rewrites with ternary logic partitioning, planner and index
variants, and write-isolation digests, and it reduces each failure to a minimal reproducer. It has a
`bolt` connector ("Neo4j or Memgraph, over Bolt") and an embedded `ladybug` connector, and its bug
table already lists native Ladybug defects. Ladybug4j serves Bolt since the server changes (313-315).

## What graphfuzz does today (source at commit `0349b85`, 2026-12-27)

- **One fixture per round.** Each round uses seed `first.seed + rounds`. Job 0 calls
  `Engine::setup(load = true)`, which for Cypher servers runs `MATCH (n) DETACH DELETE n` and then
  the generated schema statements (`engine.rs::cypher_load`). It does so only if the engine has
  `allow_wipe: true` (`require_wipe`). `connect_all` then reads digests back from every engine and
  stops with "does not hold the data it was given" when one differs. Ground truth comes from the
  generated graph (`truth.rs`). Shrinking, `describe_bugs` and corpus replay load again.
- **Writes and DDL against the engine under test:**
  - `generator.mutation_share` (0.15) controls random write queries. No per-engine key exists for
    it.
  - Write checks run in `BEGIN` ... `ROLLBACK` through `Engine::rolled_back`.
  - The Bolt `setup` drops `graphfuzz_*` indexes found by `SHOW INDEXES`.
  - The index oracle (`runner.rs::check_indexes`, sized by `checks.index_queries`) issues
    `CREATE`/`DROP INDEX` on metamorphic slots. A failed create is printed, not fatal.
- **Bolt client.** A hand-written PackStream client, `bolt://` only, that proposes Bolt 5.0-5.4.
  Ladybug4j answers 5.0-5.4.
  - Auth: `user` (empty means scheme `none`) and `password`, or the `NEO4J_PASSWORD` environment
    variable.
  - It also uses `database`, explicit transactions, and `EXPLAIN` for plans.
- **No skip-load, external or read-only option.** No command exports a round's fixture. The corpus
  keeps a small graph JSON and a `.gql` script per bug.
- **Timing.** Per-query timings in `results.jsonl` are not confirmed; only run-level seconds were
  seen. There is no performance oracle.
- **Embedded `ladybug` connector.** It uses crate `lbug` 0.22.3. Whether its storage version is 49,
  which ladybug4j reads, is unchecked. If it is, graphfuzz's embedded load could build the database
  ladybug4j then serves.

## Obstacles

- **Writes.** Ladybug4j is read-only, so the wipe, the fixture load, the write queries, the
  rolled-back write checks and the index DDL all fail against it. graphfuzz needs a per-engine
  read-only mode, and a per-round external load: it writes the round's fixture to a file, runs a
  configured command that builds the native database and restarts the ladybug4j server, waits for
  Bolt, and then runs its existing digest check. Requested upstream; see the maintainer's issue. If
  upstream declines, a fork is pinned by commit, as with `safere`.
- **Round cost.** Each round needs a native build and a server restart (seconds), against minutes of
  queries per round.
- **Native version.** Databases ladybug4j serves come from the released `v0.22.1` oracle (storage
  version 49) unless `lbug` 0.22.3 is shown to write version 49 too.
- **Unsupported features.** A query ladybug4j rejects with a stable `LBJ-*` diagnostic (Bolt
  `Neo.ClientError.Statement.UnsupportedOperationError`) is a coverage gap, not a wrong answer.
  These are counted per diagnostic, never reported as bugs. `SHOW INDEXES`, `db.awaitIndexes` and
  `EXPLAIN` support over Bolt need checking.
- **No performance oracle.** graphfuzz checks answers only; timing is ours (below).

## Decisions (maintainer, 2026-12-28)

- The reference engine is **Neo4j** (Docker, the image graphfuzz documents). Native `v0.22.1` is
  used only in triage, to tell ladybug4j bugs from native behavior.
- The harness lives in this repository under **`tools/graphfuzz/`** (pinned commit or fork commit,
  config, runner, load command, replay), with a `make` target.
- **Budget: two smaller AWS instances, about 20 hours.** For example 4 vCPU / 16 GiB each, with
  `jobs` lowered to fit Neo4j, the ladybug4j server and graphfuzz on one host. Bugs and our own
  timing are both in scope, but timing never runs on a host that is fuzzing at the same time:
  - Host 1 fuzzes all along in sessions of a few hours, triaged in between, each with its own seed
    range.
  - Host 2 fuzzes with another generator focus first, then replays the collected queries for
    timing on an otherwise idle host, with deep CPU idle states disabled and a noise cell first.
  - Local work (harness, smoke session) comes before any AWS hour.

## What Changes

1. **Harness, committed and reproducible.** A pinned graphfuzz commit (or fork commit), its
   `config.yml` for ladybug4j (`connector: bolt`, `url: bolt://localhost:7687`, no wipe, mutation
   share 0, reference Neo4j, `seed`, `timeout_ms`, `jobs`, budget), and a
   bounded runner. The runner builds graphfuzz (`cargo build --release`, artifacts in
   `CARGO_TARGET_DIR`), builds each fixture with the released oracle, starts
   `make server-run DB=...` with a timeout, runs `graphfuzz run --config ... --seed N --budget ...`,
   and stops everything. Exit code 3 means a new finding. It gets a `make` target, and nothing in
   `check` or `slowCheck` spawns it. It lives in `tools/graphfuzz/`.
2. **Performance oracle.** For every query graphfuzz ran, the runner replays it against ladybug4j
   (same Bolt server) and Neo4j with warm repeats on the idle timing host. Outliers are flagged
   above a ratio to Neo4j, and above a ratio to a baseline jar of an earlier
   tree in the same session (a HEAD-vs-HEAD noise cell first). Thresholds and repeats come from the
   design, under the AGENTS measurement rules: a laptop or a single session only nominates a
   candidate, and a candidate counts once it reproduces on the AWS host type with its scope stated.
3. **Monitoring.** Each session records server logs, JFR (the `ladybug4j.jfc` settings), memory
   status, admission counters, leaked-lease and crash reports (any `LBJ-*-internal` or a JVM crash
   is a finding by itself), timeouts, and graphfuzz's `report.md`, `results.jsonl` and corpus. Raw
   data stays in scratch storage. Committed state gets only what binds: tests, provenance rows,
   measurements and drafts.
4. **A few sessions.** A local smoke session (10 minutes, one seed), then the approved AWS budget
   (two hosts, about 20 hours, split as in Decisions), with seeds and session lengths recorded. Each session is triaged before the next one, so its findings can
   steer `generator.focus`/`weights` and the excluded features.
5. **Triage and findings.** Every reduced reproducer is replayed against native `v0.22.1` and the
   reference, then classified:
   - a ladybug4j bug: a failing unit test over an in-memory source or a committed fixture, and a
     follow-up draft (bugs grouped by cause);
   - a difference from Neo4j where ladybug4j matches native `v0.22.1`: a native semantic choice
     (documented as such) or a native defect: a row in
     `fixtures/native-v49/provenance/upstream-defects.md` (native is the oracle, not the
     specification);
   - a graphfuzz false positive or a dialect difference: reported upstream, or excluded in config
     with the reason;
   - an unsupported feature: counted per diagnostic, and a draft when a gap is common;
   - a performance outlier: a draft with its scope, attributed with the profile tooling.
   This change appends its findings as draft stubs in the README backlog. It fixes nothing itself,
   except harness defects.

## Non-goals

- Write support, or relaxing read-only behavior for a fuzzer.
- Continuous fuzzing in CI, or fuzzing by default in any gate.
- Fixing findings here: each fix is its own change. A reproducer that is cheap to pin may land here
  as a disabled-by-default test only if the design decides so.
- Fuzzing the embedded or Python paths (Bolt only; a later change may add the Python client).

## Capabilities

### New Capabilities
- `testing/external-fuzzing` (name to be settled): the harness, its bounds, the triage
  classification, and where findings go.

### Modified Capabilities
- None expected. Findings become their own changes.

## Impact

Tooling, configuration and a `make` target. The `server` module is touched only by harness needs, if
any. Possible fixture-generation additions (native databases built from graphfuzz graphs, with
manifests). Drafts and tests from the findings. No engine change in this change.
