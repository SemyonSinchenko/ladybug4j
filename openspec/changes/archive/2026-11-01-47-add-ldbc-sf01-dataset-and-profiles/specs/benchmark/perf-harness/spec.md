# Spec Delta

## ADDED Requirements

### Requirement: Pinned LDBC dataset build
One command SHALL build an LDBC SNB Interactive v1 database at scale factor 0.1 by default, or 1 on request, from the LDBC Council `CsvBasic-StringDateFormatter` archive with the released `v0.22.1` `lbug_cli`. It SHALL verify the archive and binary SHA-256 against the committed dataset manifest before extracting or running anything, and SHALL carry a finite timeout.

#### Scenario: SF0.1 builds from pinned inputs
- **WHEN** the build command runs with the default scale on a machine with network access
- **THEN** it downloads the pinned SF0.1 archive and the pinned `lbug_cli` asset, verifies both SHA-256 values, and builds the database from the vendored workload schema, COPY statements, and secondary index statements

#### Scenario: Archive checksum mismatch
- **WHEN** the downloaded archive's SHA-256 differs from the manifest
- **THEN** the command fails naming the archive and both hashes, and no database file is created

#### Scenario: Scale without a pin
- **WHEN** the build command is asked for a scale whose archive has no SHA-256 in the manifest
- **THEN** it fails before any download, naming the scale and the missing pin

### Requirement: Dataset build output is checkpointed and local
The build SHALL end with `CHECKPOINT` and a clean exit of the native shell, and SHALL fail if any `.wal`, `.wal.checkpoint`, or `.shadow` file remains next to the database. It SHALL write the database and a local build record under the git-ignored build cache, never under a tracked path. The build record SHALL hold the database SHA-256 and size, the archive and binary identities, and the build time.

#### Scenario: Clean build
- **WHEN** an SF0.1 build completes
- **THEN** the database exists under the git-ignored build cache, no WAL or shadow file is next to it, and its build record holds the database SHA-256 and size, the archive SHA-256, and the `lbug_cli` asset SHA-256 and reported version

#### Scenario: Leftover WAL
- **WHEN** a WAL or shadow file is present next to the database after the native shell exits
- **THEN** the build fails naming the file, and no build record is written

#### Scenario: Nothing is tracked
- **WHEN** an SF0.1 build completes in a clean clone
- **THEN** `git status --porcelain` reports no new or changed file

### Requirement: Committed dataset manifest
A committed dataset manifest SHALL pin every dataset input: archive URLs with SHA-256 and size, the `lbug_cli` and `liblbug` assets, and the SHA-256 of each vendored schema, COPY, and query file used. For SF0.1 it SHALL record the native row count of every node and relationship table and the native result of every compatibility query. It SHALL NOT record database file bytes or hashes, which vary per build.

#### Scenario: Manifest pins the workload
- **WHEN** the manifest is read
- **THEN** each query file it lists carries a SHA-256 equal to that file's checksum in the workload provenance, and the schema and COPY files carry SHA-256 values equal to their vendored files

#### Scenario: Manifest records SF0.1 facts
- **WHEN** the manifest is read
- **THEN** it holds a native row count for each of the 8 node tables and 23 relationship tables, and a native result for each of the 30 LDBC regression queries

#### Scenario: Relationship counts read the CSR
- **WHEN** the manifest records a relationship table's row count
- **THEN** its query counts the source node's primary key over the extension, `MATCH (a:A)-[:R]->(b:B) RETURN COUNT(a.ID)`, not `COUNT(*)`, so the count is not rewritten to `COUNT_REL_TABLE`

### Requirement: Offline manifest check in the build gate
`./gradlew check` SHALL verify the dataset manifest offline: every pin is complete and well-formed, query, schema, and COPY checksums match the committed files, every capped query has its uncapped or full companion, and every excluded or known-failing query names its reason. The check SHALL NOT use the network, a native library or binary, or any dataset file.

#### Scenario: Query file changed
- **WHEN** a vendored query file's bytes differ from the checksum the manifest records for it
- **THEN** `./gradlew check` fails naming the query file

#### Scenario: No dataset present
- **WHEN** `./gradlew check` runs in a fresh clone with no build cache
- **THEN** the dataset manifest check passes and no test reads, builds, or downloads a dataset

### Requirement: Native results captured from exact query text
The native results in the dataset manifest SHALL be captured with the released `v0.22.1` `liblbug` from the exact bytes of each vendored query file, on a database built by the pinned build command, and rendered as the native value printer renders them. A query with `LIMIT` SHALL also have a companion captured without its `LIMIT`, recorded as a derived query with that edit stated.

#### Scenario: Capped distinct companion
- **WHEN** the manifest records q05, a distinct with `LIMIT 10` and no `ORDER BY`
- **THEN** it also records an uncapped q05 companion captured from the same text without `LIMIT 10`, and names that companion in q05's entry

#### Scenario: Ordered top-k companion
- **WHEN** the manifest records q11, q17, or q19, each an `ORDER BY … LIMIT 1`
- **THEN** each has a full companion captured without `LIMIT 1`, keeps native row order, and declares its order keys and directions

### Requirement: SF0.1 compatibility check command
`./gradlew :benchmark:ldbcCompatibility -Pdb=<path> [-Pthreads=<n,…>]` SHALL open the database read-only and run every table count and compatibility query of the manifest with 1 and 4 workers by default. It SHALL print one line per query and worker count with pass, fail, excluded, or known failure, exit nonzero on any failure, and carry a finite timeout. It SHALL NOT be part of `./gradlew check`.

#### Scenario: All supported queries match
- **WHEN** the command runs against a database built by the SF0.1 build command
- **THEN** every table count and every query not listed as a known failure matches its native result with 1 and 4 workers, every known failure reports as a known failure, the command exits zero, and the database files are byte-identical before and after

#### Scenario: Missing database argument
- **WHEN** the command runs without `-Pdb`
- **THEN** it fails before opening anything, naming the missing property

#### Scenario: A result differs
- **WHEN** one query's result differs from its native capture
- **THEN** the command reports that query and worker count with the first differing row or the differing row counts, still runs the remaining queries, and exits nonzero

### Requirement: Compatibility comparison rules
The check SHALL compare an unordered query as a multiset of rendered rows. A capped distinct SHALL match its captured row count, have pairwise-distinct rows, and have every row in its uncapped companion. An ordered query SHALL match under the `processor/order-by` tie contract, using its full companion for tied runs at a window edge.

#### Scenario: Limit through a tie
- **WHEN** q11's `LIMIT 1` cuts through a run of rows tied on its order key
- **THEN** the check accepts any row of that run that the full companion holds, and rejects a row outside it

#### Scenario: Any ten distinct rows
- **WHEN** Ladybug4j returns for q05 ten pairwise-distinct rows that all appear in the uncapped companion but differ from native's ten
- **THEN** the check reports q05 as passing

### Requirement: Excluded and known-failing queries
A query the engine cannot run yet SHALL be listed in the manifest as excluded with the diagnostic ID it fails with; the check SHALL pass it only if it fails at prepare with that diagnostic. A query that fails at SF0.1 scale for a reason assigned to a follow-up change SHALL be listed as a known failure with that change's number; the check SHALL fail if it unexpectedly passes.

#### Scenario: Excluded query still fails
- **WHEN** the check reaches an excluded query that fails at prepare with its listed diagnostic
- **THEN** the check reports it as excluded, not failed

#### Scenario: Known failure still fails
- **WHEN** a query listed as a known failure still differs from its native result or fails
- **THEN** the check reports it as a known failure naming its change, not failed

#### Scenario: Excluded query becomes runnable
- **WHEN** an excluded query no longer fails with its listed diagnostic
- **THEN** the check fails and tells the user to capture and record its native result

#### Scenario: Known failure is fixed
- **WHEN** a query listed as a known failure matches its native result
- **THEN** the check fails and tells the user to remove the known-failure entry

### Requirement: Pinned Hugging Face dataset downloads
An optional command SHALL fetch a Ladybug-published Hugging Face dataset only when the manifest pins its repository, revision commit, and the SHA-256 and size of each file. It SHALL verify every file before use. It SHALL rebuild from published Parquet with the pinned `lbug_cli` when the entry provides Parquet sources and their schema.

#### Scenario: Unpinned dataset
- **WHEN** the fetch command is asked for a dataset that the manifest does not pin
- **THEN** it fails before any network access, naming the dataset

#### Scenario: File hash mismatch
- **WHEN** a downloaded file's SHA-256 differs from its pin
- **THEN** the command fails naming the file and both hashes, and leaves no database

#### Scenario: Parquet rebuild
- **WHEN** a pinned entry provides Parquet sources and a schema
- **THEN** the command builds the database with the pinned `lbug_cli`, checkpoints it, and verifies it as the LDBC build does

### Requirement: Prebuilt database acceptance
A pinned prebuilt database file SHALL be accepted only if its header reports storage version 49 and no WAL or shadow file accompanies it. Otherwise the fetch command SHALL refuse and remove the downloaded file. Downloaded datasets SHALL be stored only under the git-ignored build cache and SHALL NOT be used by `./gradlew check`.

#### Scenario: Wrong storage version
- **WHEN** a pinned prebuilt database's header reports a storage version other than 49
- **THEN** the command refuses, naming the found and the required version, and removes the downloaded file

#### Scenario: Prebuilt with a WAL
- **WHEN** a pinned prebuilt dataset includes a `.wal` or `.shadow` file
- **THEN** the command refuses, naming that file
