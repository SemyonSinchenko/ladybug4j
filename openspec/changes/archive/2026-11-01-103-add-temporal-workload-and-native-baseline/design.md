# Design

## Context

See `proposal.md` for motivation. The behavior contract is in the two spec deltas:
`specs/benchmark/temporal-workload/spec.md` (new) and `specs/benchmark/perf-harness/spec.md`
(result document and checksums).

Facts of the tree that shape the approach:
- `benchmark/harness/datasets/datasets.py` (stdlib-only) already builds the LDBC SF0.1
  database with the released `lbug_cli`, captures native results with the released `liblbug`
  in a worker subprocess, and verifies `datasets-manifest.json` offline. `check` runs that
  offline verification through `:checkDatasetManifest` under `timeout 60`.
- `tools/lbug_oracle.py` pins `ORACLE_ASSET` (`liblbug`) and `CLI_ASSET` (`lbug_cli`) and
  caches the library; `tools/lbug_capi.py` holds the ctypes layouts. Both are reused here.
- The change 102 runner reads query files of schema `ladybug4j.benchmark-queries/1` and
  rejects unknown entry fields (`QueryFile`), so per-query workload metadata (class, control,
  planted pattern) cannot live in the query file.
- The result document is `ladybug4j.benchmark-result/1` (102 D9); its checksum is 102 D6.
  `ResultChecksumTest` requires a vector for every exportable logical type and builds Arrow
  batches from every vector, so vectors of types Ladybug4j cannot export yet would break it.
- Ladybug4j exports no `TIMESTAMP`, `DECIMAL(p,s)` or `INTERVAL` yet (changes 112–114), and
  binds no parameters (change 109).
- The C API at `v0.22.1` binds prepared-statement parameters, reads `TIMESTAMP` and
  `INTERVAL` values natively, and reads `DECIMAL` only as a string
  (`lbug_value_get_decimal_as_string`, `src/include/c_api/lbug.h:1424`); the result's Arrow
  schema (`lbug_query_result_get_arrow_schema`) carries precision and scale.
- `PathSemantic` at the tag has `WALK`, `TRAIL`, `ACYCLIC`
  (`src/include/common/enums/path_semantic.h`).

## Goals / Non-Goals

**Goals:**
- Native facts that confirm or reject H1–H3 before any Java mechanism targets them.
- A dataset and query set that both engines run from identical bytes, with results that the
  same checksum definition verifies on both sides.
- Native timings in the change 102 document format, so changes 104, 116, 129, 130, 136 and
  148 read one format.

**Non-Goals:**
- A comparison tool, plots or regression thresholds.
- Java-side compatibility checking of the temporal queries; later changes compare their
  runner checksums with the manifest captures.
- Parameter binding on either side: the workload uses literals (D4).

## Decisions

### D1. Own generator, not LDBC FinBench datagen
The default and only generator in this change is a stdlib-only Python script.
FinBench datagen (Apache-2.0) was considered instead or in addition:
- it needs Spark and a Scala/JVM toolchain of its own, which `check` cannot run and which
  would make the `tiny` gate (spec “Scales and pinned outputs”) impossible;
- its output determinism across Spark versions and partition counts is not documented, and
  pinning its outputs would pin a Spark version;
- its smallest published scale is far larger than a local `small` run;
- its schema differs from the proposal's (no `currency`/`channel` on transfers, different
  table names), so either the queries or a transform layer would diverge from it.
FinBench may be added later as a separate dataset entry if a gate needs an external
reference workload; nothing in this change depends on it.

### D2. Generator
- **Location:** `benchmark/harness/temporal/generate.py`, stdlib-only, invoked by
  `datasets.py temporal` and importable by the offline check.
- **PRNG:** SplitMix64 implemented in the script (64-bit state, same finalizer as 102 D6).
  Python's `random` is not used: its derived distributions are not a documented stable
  contract. All draws are integer; distributions are built from them (inverse-CDF Zipf
  over a precomputed integer table for degrees, uniform integers for timestamps and cents).
  No floating point reaches an output byte.
- **Scales** (pinned in the manifest; edge counts approximate):

  | scale | accounts | transfers | persons | companies | merchants | built by |
  |---|---|---|---|---|---|---|
  | `tiny` | 200 | ~2k | 120 | 30 | 20 | `check` (CSV only) |
  | `small` | 100k | ~1M | 60k | 15k | 5k | agents and maintainer |
  | `medium` | 1M | ~10M | 600k | 150k | 50k | maintainer, or agents with approval |
  | `large` | 10M | ~100M | 6M | 1.5M | 500k | maintainer only |

  Seed `20261101` for every scale; the scale's name is mixed into the seed so scales are
  independent streams.
- **Time span:** 2024-01-01 00:00:00 to 2024-12-31 23:59:59, microsecond resolution.
  `Account.createdAt TIMESTAMP` is drawn before the account's first transfer, which the
  velocity queries need.
- **Shape:** out-degree Zipf exponent 1.1 capped at 5% of accounts; 2% of edges are drawn as
  repeat edges of an existing pair to create parallel edges (and one pair per 10k accounts
  with at least 10); planted patterns per 10k accounts: 5 fan-in bursts (≥20 sources into
  one account within 1 hour), 5 fan-out bursts, 10 relay chains of length 2–4 with strictly
  increasing timestamps within 24 hours, 10 structuring runs (≥5 transfers of 9,000–9,999.99
  within 1 day), 5 cycles of length 3 within 1 day. `tiny` plants at least one of each.
  The generator writes the exact planted counts to a `planted.json` next to the CSVs; the
  manifest records them per scale.
- **CSV:** header-less, `,`-separated, RFC 4180 quoting only for strings, timestamps as
  `YYYY-MM-DD HH:MM:SS.ffffff`, decimals with exactly two fractional digits, LF endings,
  rows in generation order. One file per table. Primary keys are dense `INT64` from 0.
  Endpoints: `Owns` Person→Account and Company→Account (one relationship table with two
  `FROM … TO` pairs), `SignedIn` Person→Account, `Withdraw` Account→Merchant,
  `Transfer` Account→Account.
- **Schema files:** `benchmark/harness/temporal/schema.cypher` (DDL) and `copy.cypher`
  (with a `${CSV}` path prefix substituted by the build, as `transformations.copyPathPrefix`
  does for LDBC).

### D3. Build and manifest
`datasets.py temporal --scale <s>` generates into `.build-cache/datasets/temporal-<s>/csv/`,
verifies CSV pins for scales that have them, then reuses `run_shell`, `pending_artifacts` and
`write_build_record` to build `db` with `CHECKPOINT`. The manifest gets one top-level
`temporal` object:
- `scales`: per scale its parameters, seed, `shellTimeoutSeconds`, planted counts, and for
  `tiny` and `small` the CSV `{file, sha256, sizeBytes}` list;
- `files`: SHA-256 of the generator, `schema.cypher`, `copy.cypher` and every query and query
  file (reusing `workload_problems`-style checks);
- `queries`: per query name its class (`A`, `B`, `C`, `control`), its control's name, its
  planted pattern if any, and `orderFixed`;
- `results`: per query at `small` the capture (row count, column types, both checksums,
  liblbug identity), written only by `capture-temporal`.
`--check-offline` gains: pins well-formed, file checksums match, `tiny` regenerated into a
temporary directory and compared, query metadata complete (control exists, no control of a
control, class C grid complete), every query captured, provenance verdicts present (D9),
checksum self-test over the committed vectors (D6). Generating `tiny` takes well under a
second; the task's `timeout 60` stays.

### D4. Queries
- Files: `benchmark/harness/workload/temporal/{a,b,c}NN_<slug>.cypher` and
  `<name>_ctl.cypher` for controls; query files `temporal.queries.json` (all) and one per
  class (`temporal-a.queries.json`, …), all in the change 102 format with `path` entries.
- **Literals, not parameters.** Window bounds, thresholds and rates are literals such as
  `timestamp('2024-03-01 00:00:00')`. Ladybug4j cannot bind parameters before change 109,
  and the 102 query format carries untyped JSON values that cannot express a `TIMESTAMP`
  or `DECIMAL` parameter. Literals give both engines identical text. The proposal's
  `$from`/`$to`/`$fx` were examples, not an interface.
- **Exact outputs only.** No `FLOAT`/`DOUBLE` result column: floating sums depend on
  summation order across threads and engines, which would make the order-insensitive
  checksum flaky. Rates are `DECIMAL` literals; a comparison may use `DOUBLE` internally.
- **Class C form:** `MATCH p = (a:Account)-[:Transfer*1..k]->(b:Account) WHERE … AND
  all(i IN range(1, size(rels(p)) - 1) WHERE rels(p)[i + 1].ts > rels(p)[i].ts)` plus a total
  window on first and last edge. The exact list-indexing base, `range` bounds and the default
  path semantic at the tag are verified while writing the queries and recorded in the
  provenance file (task 1.4), and the query uses the default semantic explicitly if the
  syntax allows. Existence form: `RETURN count(DISTINCT a)` over accounts with any valid
  path; counting form: `RETURN count(*)`; endpoint form: `RETURN DISTINCT a.id, b.id` with a
  start-account filter that bounds the row count at `small`.
- Control `x_ctl` keeps `x`'s `MATCH` and `RETURN` and drops every predicate on `ts` (and the
  pairwise quantifier), keeping non-temporal filters.

### D5. Native runner
- `benchmark/harness/datasets/native_runner.py`, stdlib-only, reusing `lbug_oracle`
  (library cache, pins) and `lbug_capi` (layouts, extended with the value getters it needs).
- **Process model** mirrors 102 D3: the controller validates arguments and the query file
  (same rules and exit codes as the Java runner), hashes the database, inspects the header's
  storage version, collects machine facts, then runs one `subprocess.run(..., timeout=)`
  worker per (query, fork), one at a time, with `taskset -c` when `--cpus` is given.
  Mode list is fixed to `native`.
- **Timed window:** at `v0.22.1` `Connection::execute` returns after the plan has run and the
  result sits in a materialized `FactorizedTable` (to be verified at the tag and recorded
  in the provenance file, task 1.3). The measured time is the `lbug_connection_execute` call
  alone. Draining through ctypes costs microseconds per value and would measure Python, so
  the drain and checksum run after the timer stops. This favors native relative to the Java
  runner, whose window includes the Arrow export, drain and checksum; for a thesis claim of
  “faster than native” the bias is conservative, and the gates state it. If the fact does not
  hold (results stream lazily), stop and escalate rather than time a partial execution.
- **Cold run:** `lbug_database_init` (with `max_num_threads`, `read_only = true`),
  `lbug_connection_init`, `lbug_connection_prepare`, first execute, timed separately.
- **Warm-up and statistics:** same settings, defaults, stop rule, median and nearest-rank p95
  as 102 D4, implemented in the controller over pooled fork samples.
- **Checksums:** a Python port of 102 D6 plus D6 below, reading values with the typed C API
  getters (not `lbug_value_to_string`, except `DECIMAL`).
- **Result document:** written by the controller atomically, field set identical to 102 D9;
  `engine: "native"`, `engineVersion` = reported library version, `jvm`/`codegen`/`c2` null,
  `engineOptions` = `{threads, bufferPoolBytes}`, `settings` = the runner's settings.
- The Java tests pin the field set with a small committed sample native document
  (`benchmark/src/test/resources/.../native-result-sample.json`), generated by the native
  runner over the committed benchmark-small fixture database and never hand-edited.

### D6. Checksum words for native-only types
Extending 102 D6, `mix` and `K` unchanged:
- `TIMESTAMP`: microseconds since the epoch, sign-extended to 64 bits (same word as `INT64`
  of that value);
- `DECIMAL(p,s)`: `mix(w ^ s)` where `w` is the `INT128` word of the unscaled two's-complement
  value, so `1.50` at scale 2 and `15.0` at scale 1 differ;
- `INTERVAL`: `mix(months ^ mix(days ^ mix(micros)))`, each sign-extended.
Vectors with these types go into the same `checksum-vectors.json`. `ResultChecksumTest` runs
each vector whose types are all exportable and still requires every exportable type to be
covered; the native runner's self-test runs all vectors. Changes 112–114 add the Java side,
and the existing coverage assertion then forces their vectors to run in Java.

### D7. Native compatibility capture
`datasets.py capture-temporal --db <path>` captures every workload query at `small` with
1 and 4 threads through the native runner's worker (one cold execution each), fails on any
`DOUBLE` column or thread-count disagreement, and writes `temporal.results`. `orderFixed` is
true only for queries whose `ORDER BY` covers every returned column.

### D8. Entry points
- `make temporal-dataset SCALE=small` → `datasets.py temporal --scale`, `timeout 3600s`.
- `make temporal-capture DB=<file>` → `datasets.py capture-temporal`, `timeout 2400s`.
- `make native-bench DB=<file> QUERIES=<file> [THREADS=] [CPUS=] [ARGS=]` → `native_runner.py`,
  `timeout $(BENCH_TIMEOUT)`; per-worker `--fork-timeout` default 600 s as in 102.
- `benchmark/harness/workload/ldbc-regression.queries.json` lists the 30 LDBC queries by
  `path` so both runners time the LDBC half from one file.

### D9. Provenance file
`fixtures/native-v49/provenance/temporal-hypotheses-native-facts.md`, in the style of the
existing wire-facts files. Each hypothesis has a line `Verdict H<n>: confirmed|rejected`
followed by its facts with `path:line-range` citations at the tag or a fenced `EXPLAIN`
block naming the workload query. The offline check parses only the verdict lines and
requires at least one citation or `EXPLAIN` block under each.

### D10. Baseline report
Moved to change 104. A local run on 2026-11-01 found the laptop's performance cores capped near
1.3 GHz of 4.6 GHz under load, about 3.5 times slower than earlier runs the same day; no laptop
timing is recorded as a fact. Change 104 runs the scope below on one dedicated AWS instance:
- `small` and `medium`; `large` for classes A and B only;
- native threads 1 and 4, pinned to one hardware thread per physical core;
- every workload query: cold total, warm median and p95, rows; class C additionally time
  against length bound 2, 3, 4 next to the counting form's row count, to show whether cost
  follows enumerated paths (H3) or valid ones;
- the 30 LDBC regression queries at SF0.1, natively.

## Risks / Trade-offs

- [Native timing excludes the drain while Java's includes export and checksum] → stated in
  D5 and in every gate that compares them; the bias favors native.
- [Execute may not materialize the full result at the tag] → verified as a fact first
  (task 1.3); escalate instead of timing a partial execution.
- [Class C endpoint form produces large results at `medium`] → start-account filter bounds
  rows; checksum cost is outside the timed window and bounded by the worker timeout.
- [Pure-Python generation of `large` takes long] → maintainer-only; `small` targets a few
  minutes; generation is streaming and memory-bounded by the pair table of planted patterns.
- [Literal-only queries hide parameter costs] → parameterized variants can be added after
  change 109 without changing these files.
- [Window and threshold choices make a predicate trivially selective or non-selective] →
  class A queries cover selectivities of roughly 1%, 10% and 50% of `Transfer`, recorded in
  the capture row counts.
- [A rejected hypothesis leaves a class without a target] → it stays as a control, and
  changes 124 and 129 read the verdict before starting.

## Baseline report

Recorded in change 104 (D10).
