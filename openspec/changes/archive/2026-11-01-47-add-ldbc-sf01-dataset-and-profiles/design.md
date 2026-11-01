# Design

## Context

See proposal.md for motivation; the binding behavior is in
`specs/benchmark/perf-harness/spec.md`.

What exists today:

- `benchmark/harness/workload/` vendors the 30 LDBC regression queries and the upstream
  build inputs (`schema-generation/schema.cypher`: 8 node and 23 relationship tables;
  `copy.cypher`: 31 COPY statements reading `../csv/{dynamic,static}/*.csv`;
  `build_graph.py`: 6 `CREATE ART INDEX` secondary indexes; `download_dataset.py`: the
  unpinned SF1 `CsvBasic-StringDateFormatter` archive). `provenance.yaml` and
  `checksums.json` pin every file; `tools/verify-provenance.py` checks them in `check`. The
  query constants are SF1 values.
- `tools/lbug_oracle.py` pins the released `liblbug-linux-x86_64.tar.gz` (URL, size,
  SHA-256) and its cache; `tools/lbug_capi.py` holds the ctypes layouts. The fixture
  generators capture native results through it, because the `v0.22.1` shell rewrites query
  text. `tools/mid_scale_fixture.py` builds a database with the released `lbug_cli`
  (identity in `.build-cache/oracle-v0.22.1/oracle-identity.json`), ends with
  `CHECKPOINT`, and checks for `.wal`, `.wal.checkpoint`, and `.shadow` leftovers.
- Generators expose `--check-offline`, and `check` runs it under `tools/offline_check.py`,
  which blocks network and `ctypes`.
- `NativeOracleTest` compares pipeline-fixture results with native captures: multiset, a
  capped distinct against an `uncapped` companion, and ordered entries under the change-45
  tie contract with a `full` companion. Its rendering follows the native value printer.
  All of this is test code in `main`.
- `:benchmark:profileQuery` (change 27) profiles one query into `build/perf/<timestamp>/`.
  `benchmark` is a build-support project that may depend on `:main`.
- Change 88: `v0.22.1` writes a random database UUID, so database bytes are not
  reproducible across builds; only facts are. Change 71: COPY checkpoints at commit under
  default settings, and Ladybug4j refuses any WAL or shadow artifact.
- On the small pipeline fixture, q30 fails at prepare with `LBJ-processor-intersect`
  (change 53). On SF0.1 the statistics-driven optimizer picks a plan without an intersect,
  and q30 matches native (finding of this change; see D7).
  `SECONDARY_INDEX_SCAN` is unsupported, but the planner emits plain scans, so ART
  secondary indexes in the catalog do not block queries. Their metadata is decoded
  (`IndexMetadataReader`).

## Goals / Non-Goals

**Goals:**
- A fresh clone can rebuild SF0.1 and run the compatibility check with nothing else than
  network access to the pinned assets. The expected results come from the committed manifest.
- One Python script owns everything that touches native binaries or the network; one Java
  command owns the Ladybug4j side.
- Storage defects found at this scale become follow-up changes with minimal fixtures.

**Non-Goals:**
- Byte-reproducible database files (impossible at `v0.22.1`, change 88).
- Running SF1 or any downloaded dataset locally in this change. SF1 needs the
  maintainer's approval (AGENTS.md benchmark limits).
- New query capability, SF0.1-specific query parameters, timing comparisons with native.
- A multi-query profiling command: `profileQuery` stays single-query.

## Decisions

### D1. Layout: one Python script and one manifest under `benchmark/harness/datasets/`

- `benchmark/harness/datasets/datasets.py` is stdlib-only, with subcommands:
  - `ldbc --scale 0.1|1` builds the database;
  - `capture --db <path>` captures native results into the manifest (implementer-run);
  - `hf <name>` fetches a pinned Hugging Face dataset;
  - `--check-offline` is the `check` gate.
- `benchmark/harness/datasets/datasets-manifest.json` is the committed manifest.
- The script imports `tools/lbug_oracle.py` and `tools/lbug_capi.py` with the
  `sys.path.insert(0, REPO / "tools")` pattern that `generate-wal-fixtures.py` already uses.
  It does not keep a second copy of the `liblbug` pin. It also reads the `lbug_cli` pin from
  `lbug_oracle.py`, which gains it next to `ORACLE_ASSET` (same values as the mid-scale
  manifest: SHA-256 `554b279f…5050`, reporting `Lbug 0.22.1`).
- Outputs go to `.build-cache/datasets/<dataset>/`: `archive/`, `csv/`, `db`, and
  `build-record.json`. `.build-cache/` is already git-ignored and survives `gradle clean`.
- Alternative: put the script in `tools/` next to the fixture generators. Rejected: the
  proposal places dataset scripts under `benchmark/`, and these are not fixtures.

### D2. The build replays the vendored upstream build without editing vendored files

The build runs the released `lbug_cli` on a new database with:
1. `schema.cypher`, byte for byte;
2. `copy.cypher`, with the `'../csv/` prefix replaced at run time by the absolute
   extraction directory;
3. the six `CREATE ART INDEX` statements from `build_graph.py`'s `SECONDARY_INDEXES`;
4. `CHECKPOINT;` and `:quit`.

The manifest records the replacement and the index statements as transformations. The
vendored files stay verbatim, so `verify-provenance.py` is unaffected.

- The secondary indexes are kept because they are part of the upstream build, and they
  exercise ART metadata at scale. If opening such a database fails, that is a storage
  finding (D9), not a reason to drop the indexes.
- The extraction must reach the same `dynamic/` and `static/` layout that
  `download_dataset.py` produces. COPY options stay as vendored (native auto-detects the
  CSV header and delimiter). If the SF0.1 archive needs any other change, stop and record it
  as a manifest transformation, with maintainer agreement.
- The LDBC Council publishes SF0.1 at
  `https://datasets.ldbcouncil.org/snb-interactive-v1/social_network-sf0.1-CsvBasic-StringDateFormatter.tar.zst`.
  The implementer checks HTTP 200 and records the size and SHA-256. Extraction needs
  `zstd`. The script fails with a clear message when `zstd` is missing; it does not add a
  Python dependency.
- After the shell exits, the script checks for the three WAL and shadow suffixes, then
  writes `build-record.json`: database SHA-256 and size, archive and binary identities, and
  the UTC build time.
- Timeouts: download 900 s, shell 1800 s for SF0.1 and 7200 s for SF1.

### D3. What the manifest pins, and what it does not

Pinned:
- `target` (`v0.22.1`, commit, storage 49);
- the `lbug_cli` and `liblbug` assets;
- per scale: archive URL, size, and SHA-256 (SF1 stays unpinned until D10 resolves);
- SHA-256 of `schema.cypher`, `copy.cypher`, `build_graph.py`, and each query file;
- the transformations from D2;
- for SF0.1: per-table native row counts and the native results (D4, D5).

Not pinned: database bytes or hashes, because the UUID changes per build (change 88).
Those go only to the local `build-record.json`. Results do not depend on node offsets.
Offsets may differ between builds if COPY is parallel, so the results are stable, except
for the tie and cap freedom that D6 already accepts.

`--check-offline` checks what the spec requires, with no dataset present. It also
self-tests the D8 refusal paths on synthetic temp files: a page zero declaring storage
version 48, and a `.wal` sibling.

### D4. Native capture via `liblbug` with exact query bytes

`capture` opens the built database read-only through the ctypes C API. It runs each query
file's exact bytes and renders values with `lbug_value_to_string`, as
`generate-pipeline-fixtures.py` does, so Java renders values with the same rules as
`NativeOracleTest`.

Derived companions drop the `LIMIT` clause and record the edit:
- `q05-uncapped` for q05 (`DISTINCT … LIMIT 10`, no `ORDER BY`);
- `q11-full`, `q17-full`, and `q19-full` for the `ORDER BY … LIMIT 1` queries, each with
  its declared order keys and directions.

The `capture` subcommand rewrites only the SF0.1 results section, so the manifest is
generated output and is never hand-edited.

Size guard: if the manifest would exceed 2 MiB (for example, a large q17 full companion),
the capture fails. In that case, escalate before you add a different companion shape.

### D5. Table counts as a scale check

The query constants are SF1 values, so several queries may return no rows or a zero count
on SF0.1. Verbatim queries alone would then be weak evidence. The check therefore also runs
one count per table:
- `MATCH (n:T) RETURN COUNT(*)` for each node table;
- `MATCH (a:A)-[:R]->(b:B) RETURN COUNT(a.ID)` for each relationship table, with `A` and
  `B` taken from `schema.cypher`.

The relationship shape is not `COUNT(*)`: the optimizer rewrites a keyless `COUNT(*)` over
one unfiltered extension into `COUNT_REL_TABLE`, which is a placeholder
(`LBJ-processor-count-rel-table`), so all 23 relationship counts failed in the first run.
`COUNT(a.ID)` counts the non-null primary key of every source row, which equals `COUNT(*)`,
and keeps the plan a scan and an extension over the CSR. Before the switch it matched native
`COUNT(*)` for all 23 tables with 1 and 4 workers (maintainer-confirmed, 2026-11-01).

These counts read every node group and every CSR region. The capture records them like
the queries. Once captured, `design.md` gains a short table with the native row count of
each query on SF0.1, so it is visible which queries carry evidence.

Native row count of each query on SF0.1, from the committed capture. The 31 table counts
are in the manifest, each one row.

| Query | Native rows | Value | Note |
|---|---:|---|---|
| q01 | 0 |  | no rows: weak evidence |
| q02 | 0 |  | known failure, change 47.1; no rows: weak evidence |
| q03 | 0 |  | no rows: weak evidence |
| q04 | 0 |  | no rows: weak evidence |
| q05 | 0 |  | no rows: weak evidence |
| q05-uncapped | 0 |  | companion of q05; no rows: weak evidence |
| q06 | 0 |  | no rows: weak evidence |
| q07 | 0 |  | no rows: weak evidence |
| q08 | 1 | 13194139534410 |  |
| q09 | 0 |  | no rows: weak evidence |
| q10 | 0 |  | no rows: weak evidence |
| q11 | 1 | 32, Deccan_360 |  |
| q11-full | 1026 |  | companion of q11 |
| q12 | 1 | 550 | known failure, change 47.1 |
| q13 | 1 | 0 | zero or false: weak evidence |
| q14 | 1 | 11 |  |
| q15 | 1 | 15 |  |
| q16 | 1 | 0 | zero or false: weak evidence |
| q17 | 1 | Hamid_Karzai, 6 |  |
| q17-full | 376 |  | companion of q17 |
| q18 | 1 | 2 |  |
| q19 | 1 | China, 21 |  |
| q19-full | 42 |  | companion of q19 |
| q20 | 1 | 0 | known failure, change 47.1; zero or false: weak evidence |
| q21 | 1 | False | zero or false: weak evidence |
| q22 | 1 | True |  |
| q23 | 1 | False | zero or false: weak evidence |
| q24 | 1 | False | zero or false: weak evidence |
| q25 | 1 | False | zero or false: weak evidence |
| q26 | 1 | False | zero or false: weak evidence |
| q27 | 1 | False | zero or false: weak evidence |
| q28 | 1 | True |  |
| q29 | 1 | False | zero or false: weak evidence |
| q30 | 1 | True |  |

### D6. The Java check is a `benchmark` command with its own comparator

`LdbcCompatibility` is a main class in `benchmark`, run by a `JavaExec` task
`ldbcCompatibility` shaped like `profileQuery`. It has a 30-minute timeout, takes
`-Pdb=<path>` (required) and `-Pthreads=<n,…>` (default `1,4`), and uses `workingDir =
rootDir`.

For each manifest entry and worker count, it:
1. opens the database read-only through `Database` and `Connection`;
2. reads every batch;
3. renders values as `NativeOracleTest.render` does (DATE ISO, BOOL `True`/`False`,
   DOUBLE `%f` half-even, other values by `toString`);
4. compares the results under the comparison rules in the spec;
5. prints one result line.

The database files are hashed before and after the run, and any change fails the check.

The comparator (multiset, capped, ordered under the tie contract) is reimplemented in
`benchmark` main code, about 150 lines, with unit tests in `benchmark/src/test`. The test
cases are hand-built and mirror the `NativeOracleTest` contract.

Alternatives rejected:
- Moving the `NativeOracleTest` helpers into `main` production code would put test logic
  into the library API.
- Making `main` tests depend on `:benchmark` would reverse the build-support edge.

The manifest JSON is read by a small local reader in `benchmark`, like the `MiniJson`
copies already in test code. No JSON dependency is added.

The default codegen mode is used, because change 89 changes the default next.

### D7. Excluded and known-failing entries

A manifest entry may carry:
- `excluded: {diagnosticId}`;
- `knownFailure: {change, reason}`, where `change` is the follow-up number as a string
  (for example `"47.1"`).

The check behaves as the spec states for both. This keeps the evidence honest without
weakening a comparison. A known failure gets the follow-up change number that the
maintainer assigns.

Outcome at implementation (maintainer-confirmed, 2026-11-01):
- No entry is excluded. q30 was planned as excluded, but on SF0.1 it prepares and matches
  native, so it is captured and compared like the other queries. The exclusion mechanism
  stays for queries a later dataset or workload cannot run.
- q02, q12, and q20 are known failures of change 47.1: `Post.content` and
  `Comment.content` are string column chunks of several segments, which the reader rejects
  (`string body expects exactly one segment`). Its proposal holds the minimal recipe.

### D8. Hugging Face entries

An entry pins:
- `repo` and a 40-hex `revision` commit;
- per file: path, size, and SHA-256. These come from the Hub tree API's LFS `oid`, so
  pinning does not need a download.

The script then follows one of two paths:
- **Parquet path:** used when the entry lists Parquet files and a schema file, either
  pinned from the dataset or committed under `benchmark/harness/datasets/<name>/` with its
  provenance. The script runs the same shell, checkpoint, and leftover check as D2.
- **Prebuilt path:** reads the storage version from page zero at the offset that `DatabaseHeader` decodes
  and the `fixtures/native-v49/header/` negatives cover. It refuses any
  version other than 49 and any WAL or shadow sibling, and removes the download.

Downloads use `urllib` with timeouts, go to `.build-cache/datasets/hf-<name>/`, and are
never read by `check`.

This change pins `ladybugdb/lsqb-sf1` if the Hub reports it at implementation time. The
implementer checks this with metadata API calls only. Fetching it is maintainer-run.

### D9. Storage failures and profiles

If a table count or query fails at SF0.1 because of storage (decode error, wrong rows),
the implementer stops. They reduce the failure to a minimal fixture recipe, report it to
the maintainer, and add a `knownFailure` entry once the follow-up has a number. The defect
is not fixed in this change.

Profiles: `make profile-query DB=… QUERY=@benchmark/harness/workload/queries/qNN.cypher`
runs for each runnable query with the default warmups. The raw `build/perf/` outputs are
copied to `.agents-memory/`. This design records only the run's scope and any failures,
not timings.

Run at implementation (2026-11-01, local container, smoke only, not a benchmark): one
`make profile-query` per query on the SF0.1 database built by `make ldbc-dataset`, default
codegen mode and 3 warmups, for the 27 queries that run (all except the change 47.1 known
failures q02, q12, and q20). All 27 profiles completed without failure. No full warm/cold
matrix or SF1 run was made.

### D10. Commands people run

Make targets, each under `$(TIMEOUT)`:
- `make ldbc-dataset [SCALE=0.1]` runs `datasets.py ldbc`;
- `make ldbc-capture DB=…` runs `datasets.py capture`;
- `make ldbc-compatibility DB=… [THREADS=1,4]` runs `:benchmark:ldbcCompatibility`;
- `make hf-dataset NAME=…` runs `datasets.py hf`.

Root `build.gradle.kts` adds `checkDatasetManifest`, an Exec under
`tools/offline_check.py` that runs `datasets.py --check-offline`, wired into `check`.

The help text says what each command does in user terms. It does not mention scale-factor
internals or JVM flags.

## Risks / Trade-offs

- [Several SF0.1 query results are empty because the constants are SF1 values] → D5 table
  counts plus the recorded per-query row counts. Parameter variants for SF0.1 would be new
  queries and are out of scope.
- [Opening a database with secondary ART indexes fails at scale] → treat it as a D9 storage
  finding with a follow-up change. Do not drop the indexes silently.
- [The LDBC Council URL moves or the archive changes] → the SHA-256 pin makes this a clear
  failure. Re-pinning is a reviewed manifest change.
- [The comparator duplicates `NativeOracleTest` logic] → both implement the
  `processor/order-by` tie contract and are unit-tested. If they drift, the scenarios catch
  it.
- [Smoke output location] → `openspec/README.md` (Change order intro) says smoke outputs go
  into the change's own directory. The proposal says profile results stay in
  `.agents-memory/` and are never committed. This design follows the proposal: no timing
  numbers here, only scope and failures. The maintainer should confirm this.
- [The manifest grows with large companions] → the D4 2 MiB guard.

## Open Questions

- SF1 archive pin: recording its SHA-256 needs a one-off download of the SF1 archive. Until
  the maintainer approves that download, SF1 stays unpinned, and the build refuses SF1 with
  the "Scale without a pin" failure. The answer changes only one manifest entry.
- Whether `ladybugdb/lsqb-sf1` exists and offers Parquet sources with a schema, or only a
  prebuilt database. D8 handles both paths. If it does not exist, the entry list stays
  empty until the maintainer names a dataset.
