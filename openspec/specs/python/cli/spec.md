# cli Specification

## Purpose

The `ladybug4j` console command: how its options map onto JVM and engine settings, how it validates them before the JVM starts, and how it runs one query non-interactively, reads queries in a minimal REPL, or starts the terminal interface of `python/tui`.

## Requirements

### Requirement: Console commands
The package SHALL install a console command `ladybug4j` with the form `ladybug4j DB_PATH [options] [-c QUERY | -f FILE | --tui]`, also runnable as `python -m ladybug4j`, with `-c`, `-f`, and `--tui` mutually exclusive and the interactive REPL without any of them, and a command `ladybug4j-tui DB_PATH [options]` behaving exactly as `ladybug4j DB_PATH --tui [options]`, including option validation, `--help`, and exit statuses.

#### Scenario: Query from the command line or a file
- **WHEN** `ladybug4j DB -c QUERY` is run on a committed fixture database with a supported query, and `ladybug4j DB -f FILE` with a file holding one query, or `-f -` with the query on standard input
- **THEN** the command prints the query's rows in the table format to standard output and exits with status 0, running a file's whole text as one query

#### Scenario: Both -c and -f
- **WHEN** both `-c` and `-f` are given
- **THEN** the command exits with status 2 and a usage message, and no JVM starts

#### Scenario: Same as --tui
- **WHEN** `ladybug4j-tui DB --max-rows 500` is run
- **THEN** the TUI starts on `DB` with a row cap of 500, as `ladybug4j DB --tui --max-rows 500` does

#### Scenario: Query options rejected
- **WHEN** `ladybug4j-tui DB -c QUERY` is run
- **THEN** the command exits with status 2 and a usage message, and no JVM starts

### Requirement: One option table
Every option SHALL be defined in one table in code that names its engine or JVM target and its help text for people, and `--help` SHALL be generated from that table. `--help` is written for people: it SHALL show what each option does, its accepted values, and its default where one applies, and SHALL NOT show engine or JVM targets. The options SHALL be `--max-memory`, `--threads`, `--codegen`, `--work-dir`, `--max-spill`, `--log-dir`, `--log-level`, `--jvm-arg`, `--output`, and `--max-rows`.

#### Scenario: Help is written for people
- **WHEN** `ladybug4j --help` is run
- **THEN** it exits with status 0 without starting a JVM, lists every option of the table with its help text and its default where one applies, and shows no engine or JVM target

#### Scenario: Mapping table test
- **WHEN** each option of the table is given a valid value
- **THEN** the resulting start configuration and database options carry exactly the mapped value, and no other setting changes

### Requirement: Option mapping
`--max-memory` SHALL set the process memory limit of the start configuration. `--threads` SHALL set the database's worker count. `--codegen` SHALL accept the `Database` codegen modes `interpreted` and `adaptive`. `--log-dir` and `--log-level` SHALL set the start configuration's log directory and level, and each `--jvm-arg` SHALL add one extra JVM option.

#### Scenario: Options reach the database and JVM
- **WHEN** the command runs with `--codegen interpreted --threads 3 --jvm-arg -XX:+UseZGC --jvm-arg -Dx=1`
- **THEN** the database is opened in interpreted mode with a worker count of 3, and the JVM starts with both options, in that order, after the package's own options

### Requirement: Memory sizes
`--max-memory` and `--max-spill` SHALL accept a non-negative integer number of bytes or a number with one of the binary suffixes `K`, `KiB`, `M`, `MiB`, `G`, `GiB`, `T`, `TiB`, case-insensitive, each a power of 1024. Any other text, a fraction, or a value that overflows a signed 64-bit integer SHALL be rejected.

#### Scenario: Suffixes
- **WHEN** `--max-memory` is `4GiB`, `4g`, or `4294967296`
- **THEN** the process memory limit is 4,294,967,296 bytes in each case

#### Scenario: Malformed size
- **WHEN** `--max-memory` is `4.5G`, `-1G`, `4GB`, or `99999999999T`
- **THEN** the command exits with status 2, the message names the option and the accepted forms, and no JVM starts

### Requirement: Options are validated before the JVM starts
Every option value SHALL be checked before the JVM starts. An invalid value SHALL make the command print one error line `LBJ-python-invalid-argument: <message>` naming the option to standard error and exit with status 2.

#### Scenario: Memory limit out of range
- **WHEN** `--max-memory` is larger than the container-aware physical memory, or so small that the data budget of its split is below the published minimum budget
- **THEN** the command exits with status 2, the message states the requested and the available bytes, or the smallest accepted `--max-memory`, and no JVM starts

#### Scenario: Invalid threads or managed JVM argument
- **WHEN** `--threads` is `0`, negative, or not an integer, or a `--jvm-arg` sets the class path, the heap size, the direct memory size, or another option the package manages
- **THEN** the command exits with status 2 naming the option or argument, pointing to `--max-memory` for memory sizing, and no JVM starts

### Requirement: Output formats
`--output` SHALL select how `-c`/`-f` rows reach standard output: `table` (default) as aligned text with a header row and empty cells for nulls; `csv` as RFC 4180 CSV with a header row and empty fields for nulls; `json` as JSON Lines, one object per row keyed by column name with JSON `null` for nulls; `arrow` as one Arrow IPC stream. Rows SHALL be written batch by batch as the result stream delivers them, without first reading the whole result. In `table` format the column widths SHALL come from the header and the first non-empty batch; a later wider value widens only its own line.

#### Scenario: CSV and JSON output
- **WHEN** a query whose result has a string with a comma and a quote, `INT64`, `DATE` and null values is run with `--output csv` and with `--output json`
- **THEN** the CSV is the header row and the rows with the string quoted and the quote doubled and the null as an empty field; each JSON line parses as one object keyed by column name with integers as exact numbers, nulls as `null`, and `DATE` values as the strings of their Arrow cast to string

#### Scenario: Arrow output
- **WHEN** a query is run with `--output arrow` with standard output a pipe, and with standard output a terminal
- **THEN** the piped output reads back with pyarrow as one IPC stream whose schema and rows equal `get_as_arrow()` of the same query; the terminal case exits with status 2 before the JVM starts, stating that binary output needs a redirect

#### Scenario: Empty result
- **WHEN** a query returns no rows
- **THEN** `table` and `csv` print only the header, `json` prints nothing, and `arrow` writes a stream with the schema and no batches

#### Scenario: Output is written per batch
- **WHEN** the table writer receives a first batch with short values and a second batch with a longer value in the same column
- **THEN** the header and the first batch's lines are written before the second batch arrives, aligned to the first batch's widths, and the second batch's long value widens only its own line

### Requirement: Graph, timestamp, and interval values in text output
The `table` and `csv` formats SHALL write node, relationship, path, and graph-list values, and timestamp and `INTERVAL` values at any depth, as python/embedding "Value text rendering" defines. `json` SHALL write a node or relationship as an object keyed by field name and a path as an object with keys `_NODES` and `_RELS` holding arrays of such objects, with `null` for null fields; `arrow` SHALL write the struct unchanged.

#### Scenario: Graph values as CSV
- **WHEN** `MATCH (n:P) RETURN n ORDER BY n.id LIMIT 2`, a query returning a path value, and `MATCH (n:T) RETURN n` over a node with `TIMESTAMP` 2020-01-01 00:00:00.5, `TIMESTAMP_TZ` epoch and `INTERVAL` fields are run with `--output csv`
- **THEN** each field's unquoted text equals the native `v0.22.1` `-m csv` text of that row, containing `2020-01-01 00:00:00.5`, `1970-01-01 00:00:00+00` and the interval text

#### Scenario: Graph values as JSON
- **WHEN** the node and path queries are run with `--output json`
- **THEN** each line's node is an object with keys `_ID`, `_LABEL` and the property names, each path an object with keys `_NODES` and `_RELS` of such objects, with `null` for null fields

#### Scenario: Interval as CSV
- **WHEN** `RETURN interval('1 year 2 mons 3 days 04:05:06.5') AS i` runs with `--output csv`
- **THEN** the cell is `1 year 2 months 3 days 04:05:06.5`

### Requirement: Exit status and errors
A non-interactive run SHALL exit with status 0 on success, 1 when opening the database, running, or reading the query raises a package error, 2 for usage and option errors, and 130 when interrupted. A package error SHALL be printed to standard error as one line `<code>: <message>`, with no Python traceback.

#### Scenario: Query errors
- **WHEN** `-c` is given a query with a syntax error, and a query using an unsupported clause
- **THEN** the command exits with status 1 and standard error is one line starting with `LBJ-client-parser: `, or with that feature's stable diagnostic

#### Scenario: Interrupt
- **WHEN** SIGINT arrives while a `-c` query runs
- **THEN** the query is cancelled, nothing more is written to standard output, and the command exits with status 130

### Requirement: Minimal REPL
Without `-c`/`-f` the command SHALL read queries from standard input until end of input or `:quit`. A query SHALL end at a line whose text ends with `;`. Each query's rows SHALL be printed in the selected output format, other than `arrow`; a failing query SHALL print its error line and the REPL SHALL continue. Ctrl-C SHALL cancel a running query or discard a partly typed one and return to the prompt.

#### Scenario: Queries, errors and quit
- **WHEN** standard input holds a query with a syntax error, then two supported queries, each ending with `;`, then `:quit`
- **THEN** the error line is printed, both results are printed in order, and the command exits with status 0

#### Scenario: Multi-line query
- **WHEN** a query spans three lines and only the last ends with `;`
- **THEN** the three lines run as one query

#### Scenario: REPL rejects arrow output
- **WHEN** the REPL is started with `--output arrow`
- **THEN** the command exits with status 2 before the JVM starts

### Requirement: TUI mode
`--tui` SHALL start the interactive terminal application on the database instead of the REPL, mutually exclusive with `-c` and `-f` and not combined with `--output`. The command SHALL exit with status 0 when the user quits, 1 when opening the database fails (the error line printed before the interface starts), and 2 for usage and option errors, including a missing `tui` extra, reported before the JVM starts as one `LBJ-python-optional-dependency` line naming the extra.

#### Scenario: Start and quit
- **WHEN** `ladybug4j DB --tui` is run on a committed fixture database in a terminal and the quit key is pressed
- **THEN** the interface starts on that database, and the command exits with status 0

#### Scenario: Combined with a query or output format
- **WHEN** `--tui` is given together with `-c`, `-f`, or `--output`
- **THEN** the command exits with status 2 and a usage message, naming `--output` in the last case, and no JVM starts

#### Scenario: Database cannot be opened
- **WHEN** `ladybug4j MISSING --tui` is run with a path that is not a database
- **THEN** the command prints the opening error as one `<code>: <message>` line to standard error and exits with status 1 without drawing the interface

#### Scenario: Textual absent
- **WHEN** `ladybug4j DB --tui` is run in an environment without Textual
- **THEN** standard error is one line starting with `LBJ-python-optional-dependency: ` that contains `ladybug4j[tui]`, the exit status is 2, and no JVM starts

### Requirement: Row cap option
`--max-rows` SHALL set the most rows the TUI reads of one result. It SHALL accept a positive integer, by default 10,000. It applies only with `--tui`; given without `--tui`, or with a value that is not a positive integer, the command SHALL exit with status 2 naming `--max-rows` before the JVM starts.

#### Scenario: Value reaches the TUI
- **WHEN** the command runs with `--tui --max-rows 500`
- **THEN** the TUI reads at most 500 rows of each result

#### Scenario: Invalid use
- **WHEN** `--max-rows 500` is given with `-c`, or `--max-rows` is `0`, negative, or not an integer
- **THEN** the command exits with status 2 naming `--max-rows` (stating that it applies only to `--tui` in the first case), and no JVM starts

### Requirement: One-file TUI executable
A `make python-tui` target SHALL build a one-file executable `ladybug4j-tui`, packed like `ladybug4j-cli` with the package, its locked Python dependencies including the `tui` extra, a Python interpreter, and a trimmed Java runtime, so it runs without an installed Python or JDK.

#### Scenario: Executable starts the TUI
- **WHEN** `make python-tui` has built the executable and it is run in a terminal on a committed fixture database and then quit
- **THEN** the interface starts without `JAVA_HOME` set and the executable exits with status 0

#### Scenario: Executable help
- **WHEN** the built executable is run with `--help`
- **THEN** it prints the TUI's options with their help text and exits with status 0 without starting a JVM

### Requirement: Work directory options
`--work-dir` SHALL set the database's work directory: spilling is on, with spill files under its `spill` subdirectory; without it spilling SHALL be off. The command SHALL NOT switch stage profiles on, so no stage profile is read or written. The directory SHALL be an existing writable directory or creatable, and the engine SHALL create it when the database opens. `--max-spill` SHALL set the spill quota and SHALL be accepted only with `--work-dir`. Engine semantics are those of `common/memory` and `common/spill`. `--help` SHALL describe both options in words for people.

#### Scenario: Work directory help text
- **WHEN** `ladybug4j --help` is run
- **THEN** it says that `--work-dir` holds temporary files used when a query needs more memory than allowed and that without it such a query fails, and that `--max-spill` limits the disk space of the temporary files

#### Scenario: Work directory options reach the database
- **WHEN** the command runs a query with `--work-dir` naming a directory that does not exist yet and `--max-spill 1G`
- **THEN** the database opens with that work directory and a quota of 1,073,741,824 bytes, and its `spill` subdirectory exists and holds no spill file after the command exits

#### Scenario: Invalid work directory options
- **WHEN** `--work-dir` names an existing regular file, or `--max-spill 1G` is given without `--work-dir`
- **THEN** the command exits with status 2 naming `--work-dir`, or both options, and no JVM starts
