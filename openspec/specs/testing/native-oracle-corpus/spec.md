# native-oracle-corpus Specification

## Purpose

Defines the test corpora and harness checks that pin the query front end, planner, optimizer and expression engine: committed corpora captured from the native Ladybug `v0.22.1` oracle with their beyond-native records, parser and plan goldens, interpreter work counters, and the differential and JIT checks of the expression tiers.

## Requirements

### Requirement: Binder compatibility corpus
Binding SHALL be checked against committed expectations, with provenance, captured from the released `v0.22.1` library: accept/reject agreement with the error category (binder, catalog, conversion, runtime, overflow) and offending construct, and output column names and types, covering nulls, Unicode constants, dates, aggregate aliases and LDBC regression queries; native message text is not compared. Unit tests SHALL also pin the semantics. No test run by `check` SHALL invoke the native library.

#### Scenario: Regression columns match captured native expectations
- **WHEN** each LDBC regression query is bound by Ladybug4j
- **THEN** column names and logical types equal the committed captured native expectations

#### Scenario: Oracle corpus coverage
- **WHEN** the binder corpus check runs
- **THEN** every supported function, every native binder error kind in scope, and every unsupported feature identity has at least one corpus entry

### Requirement: Binder corpus coverage by type
The binder corpus SHALL hold natively captured entries over schemas with every integer type and a `SERIAL` key, `FLOAT`, `DOUBLE`, `DECIMAL` of precisions 4, 9, 18 and 38, `INT128`, `UINT128`, `DATE`, each timestamp type and `INTERVAL`, for literals, type names, implicit casts, common and result types, explicit casts and folding failures, comparisons, aggregates, RANGE, `UNION_EXTRACT(u, 'tag')` and typed parameters (C API typed binds). A category without an entry SHALL fail the check.

#### Scenario: Corpus covers the types
- **WHEN** the binder corpus test runs
- **THEN** it fails if a listed category has no entry, every entry's names, types and values equal the native capture and every rejected entry fails in the captured error category, except `beyond-native` entries, and entries Ladybug4j rejects as unsupported name their stable diagnostic

#### Scenario: Native parameter captures
- **WHEN** the binder corpus test runs the parameter entries with the same typed values the generator passed to `liblbug`
- **THEN** every column name and column type equals the capture, and every captured error is an error of the same category

### Requirement: Beyond-native corpus entries
A `beyond-native` entry SHALL record a deliberate departure from native, with native's outcome (`bound` for a defect) and a `native-failure` kind: `crash`, `internal-error`, `assertion`, `binder-error` (native rejects an extension), `defect`, `error-message` (both reject), `wraps` (native folds a wrapped value) or `overflow-error`; other kinds are rejected. The test SHALL require a binder error for `error-message`, an overflow error for `wraps`, binding otherwise; unit tests pin each result.

#### Scenario: Kinds of departure
- **WHEN** the corpus test runs the entries for a parameter in a lambda body, `case-null-when-simple` and `float-cast-fold-overflow-uint32`
- **THEN** the recorded native outcomes are the internal assertion, `bound` and the overflow error for `CAST(-0.5 AS UINT32)`, and Ladybug4j binds each query

#### Scenario: Unknown kind rejected
- **WHEN** the binder fixture generator reads a `beyond-native` entry whose `native-failure` is not one of the listed kinds
- **THEN** it fails and names the allowed kinds

#### Scenario: Interval divergences are recorded
- **WHEN** the binder fixtures are regenerated
- **THEN** `interval('1 month') = interval('30 days')` is recorded as `beyond-native` of kind `defect` with native outcome `bound`, `interval('1 day') * 2` as kind `binder-error`, and every other interval entry equals its native capture

#### Scenario: Rejected beyond-native entries
- **WHEN** the corpus test runs `list-append-mismatch` and `int-width-arith-folded`
- **THEN** the first fails with a binder error naming `LIST_APPEND` and its argument types, and the second with an overflow error naming `0 - 5` and `UINT8`

### Requirement: Parser goldens and corpus
Each committed benchmark query file (`q01.cypher` to `q30.cypher`) SHALL parse, identically when repeated and across threads, into one `QUERY` whose AST rendering with raw names and spans equals its golden. Each statement of the committed corpus the native oracle parses SHALL give a supported AST or the expected unsupported feature identifier and span, covering every statement type and unsupported clause and expression category; a feature identifier without an entry fails the coverage check.

#### Scenario: All goldens match
- **WHEN** the parse golden test runs over the committed query files
- **THEN** every query yields one `QUERY` statement and its rendering equals the committed golden

#### Scenario: Parsing is deterministic
- **WHEN** the same query is parsed repeatedly and on several threads
- **THEN** every result renders identically

#### Scenario: Corpus outcomes are stable
- **WHEN** the corpus test runs
- **THEN** every entry produces its recorded outcome and feature identifier, and no entry is silently accepted with a construct dropped

#### Scenario: Corpus coverage is checked
- **WHEN** a feature identifier exists without a corpus entry
- **THEN** the coverage check fails

### Requirement: Expression fixture equivalence
Every implemented scalar operation SHALL be evaluated over the committed native expression fixture values (NaN, ±0.0, ±inf, subnormals, extremes, all-ones words, decimals at `±(10^p − 1)`, rounding ties, pre-epoch values with sub-unit remainders, each timestamp unit's `INT64` limits); every value, bit pattern and null SHALL equal the native capture and every captured error be raised with its kind, except records whose kind ends in `-beyond-native`, holding Ladybug4j's result next to native's.

#### Scenario: Native fixture equivalence
- **WHEN** each implemented function is evaluated over the native expression fixture values through the scalar evaluators
- **THEN** every value and null equals the captured native result and every captured error is raised with its kind, except in the `-beyond-native` records, where the result equals the recorded Ladybug4j result

### Requirement: Differential coverage
Every kernel definition SHALL be differentially tested through the build-time kernels, the fused stages and the row reference evaluator over seeded inputs covering nulls, empty and multibyte strings, dates, extreme values, floating NaNs, signed zeros and infinities, all selection forms, tails, slices, flat and unflat inputs, errors and multi-worker execution, floating values compared by bit pattern.

#### Scenario: Seeded differential run
- **WHEN** the seeded differential suite runs every definition over its input matrix
- **THEN** values, validity, selections and first errors are identical across fused, build-time kernel and row reference results

### Requirement: Generated-stage regression coverage
Every expression-stage region of the LDBC regression plan fragments whose nodes are all supported SHALL run generated in eager mode, every executable fragment SHALL return the scalar and row reference results, and every native-oracle pipeline query SHALL return its captured native result with code generation enabled. The regression plans are a regression set, not an acceptance target.

#### Scenario: Regression regions are generated
- **WHEN** the regression plan fragments that map are executed in eager and verification modes on the benchmark fixture database
- **THEN** every eligible region reports generated execution, every other region reports `EMPTY` or its fallback reason, and every result multiset equals the scalar and row reference results

#### Scenario: Native oracle queries
- **WHEN** the native-oracle pipeline queries, including the aggregate, distinct, join and top-k ones, are executed in eager and verification modes
- **THEN** every result multiset equals the native oracle result, and no verification error is raised

### Requirement: JIT deoptimization guard
A generated dense kernel loop and the helpers inlined into it SHALL keep branches on once-per-batch facts (batch end, buffer end) outside the loop, in a separate method. A test SHALL warm steady-state dense loops of representative kernels in a fresh JVM compiling in the foreground (`-Xbatch`) and fail when a kernel method or bitmap helper is deoptimized more than twice after the fixed warm-up.

#### Scenario: Last bitmap word
- **WHEN** a dense loop processes a batch whose row count is not a multiple of 64
- **THEN** no word load or store inside the loop takes a byte-wise path: the loop runs only when every bitmap it touches word-wise is padded through the batch's last row, checked once before the loop, and an unpadded foreign bitmap runs the per-row loops

#### Scenario: No recompilation storm
- **WHEN** the guard test warms `INT64` and `DOUBLE` compare kernels with and without nulls over `ALL` and `BITMASK` selections
- **THEN** no kernel method or bitmap helper is deoptimized more than twice after warm-up

### Requirement: Interpreter work counters
The test row interpreter SHALL count, per run, the rows produced by each operator ID, the property values read (once per produced row and scanned or extended property), the relationship edges expanded, and the rows passed through flattens, deterministically for a plan and graph. They are reference measurements of logical work, not physical-execution claims.

#### Scenario: Deterministic counters
- **WHEN** a reference plan runs twice on the same seeded graph
- **THEN** both runs report identical counters

#### Scenario: Cheaper access reads less
- **WHEN** a primary-key equality query runs with the reference plan and with a chosen primary-key scan, and a plan with a build-to-probe semi mask runs against the same plan without it
- **THEN** each pair returns the same result, the primary-key variant reads fewer property values and produces fewer scan rows, and the masked plan produces no more probe-scan rows, strictly fewer where the build side filters keys

### Requirement: Reviewed work-savings golden
A work-savings report SHALL compare the interpreter work of each optimized golden plan with its reference plan on a fixed seeded graph, statistics derived from the same graph, as a reviewed golden pinning rows per operator ID and kind. A query regresses when its optimized plan exceeds the reference in rows, property values read, expanded edges or flattened rows; every regression MUST carry a recorded reason.

#### Scenario: Savings report
- **WHEN** the work-savings test runs every golden query on its fixed seeded graph
- **THEN** the counters equal the reviewed golden, the primary-key, existence and SIP queries show a strict saving in property values read or expanded edges, and every regression has a recorded reason

#### Scenario: Perturbed golden
- **WHEN** a counter in the reviewed golden is changed, including one operator's rows with the totals unchanged
- **THEN** the test fails
