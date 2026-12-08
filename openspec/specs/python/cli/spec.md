# cli Specification

## Purpose

The `ladybug4j` console command: how its options map onto JVM and engine settings, how it validates them before the JVM starts, and how it runs one query non-interactively, reads queries in a minimal REPL, or starts the terminal interface of `python/tui`.

## Requirements

### Requirement: Console entry point
The package SHALL install a console command `ladybug4j` with the form `ladybug4j DB_PATH [options] [-c QUERY | -f FILE | --tui]`, also runnable as `python -m ladybug4j`. `-c`, `-f`, and `--tui` SHALL be mutually exclusive. With none of them, the command SHALL run the interactive REPL.

#### Scenario: Query from the command line
- **WHEN** `ladybug4j DB -c QUERY` is run on a committed fixture database with a supported query
- **THEN** the command prints the query's rows in the table format to standard output and exits with status 0

#### Scenario: Query from a file
- **WHEN** `ladybug4j DB -f FILE` is run with a file that holds one query, or with `-f -` and the query on standard input
- **THEN** the command runs the file's whole text as one query and prints its rows as for `-c`

#### Scenario: Both -c and -f
- **WHEN** both `-c` and `-f` are given
- **THEN** the command exits with status 2 and a usage message, and no JVM starts

### Requirement: One option table
Every option SHALL be defined in one table in code that names its engine or JVM target and its help text for people, and `--help` SHALL be generated from that table. `--help` is written for people: it SHALL show what each option does, its accepted values, and its default where one applies, and SHALL NOT show engine or JVM targets. The options SHALL be `--max-memory`, `--threads`, `--codegen`, `--spill-dir`, `--max-spill`, `--log-dir`, `--log-level`, `--jvm-arg`, `--output`, and `--max-rows`.

#### Scenario: Help is written for people
- **WHEN** `ladybug4j --help` is run
- **THEN** it exits with status 0 without starting a JVM, lists every option of the table with its help text and its default where one applies, and shows no engine or JVM target

#### Scenario: Mapping table test
- **WHEN** each option of the table is given a valid value
- **THEN** the resulting start configuration and database options carry exactly the mapped value, and no other setting changes

### Requirement: Option mapping
`--max-memory` SHALL set the process memory limit of the start configuration. `--threads` SHALL set the database's worker count. `--codegen` SHALL accept `interpreted`, `eager`, `tiered`, and `verify`, where `verify` means eager compilation with scalar verification. `--log-dir` and `--log-level` SHALL set the start configuration's log directory and level, and each `--jvm-arg` SHALL add one extra JVM option.

#### Scenario: Codegen verify
- **WHEN** the command runs with `--codegen verify`
- **THEN** the database is opened with eager compilation and scalar verification on

#### Scenario: Threads
- **WHEN** the command runs with `--threads 3`
- **THEN** the database is opened with a worker count of 3

#### Scenario: Repeated JVM arguments
- **WHEN** the command runs with `--jvm-arg -XX:+UseZGC --jvm-arg -Dx=1`
- **THEN** the JVM starts with both options, in that order, after the package's own options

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

#### Scenario: Memory limit above physical memory
- **WHEN** `--max-memory` is larger than the container-aware physical memory
- **THEN** the command exits with status 2, the message states the requested and the available bytes, and no JVM starts

#### Scenario: Data budget below the minimum
- **WHEN** `--max-memory` is so small that the data budget of its split is below the published minimum budget
- **THEN** the command exits with status 2, the message states the smallest accepted `--max-memory`, and no JVM starts

#### Scenario: Invalid threads
- **WHEN** `--threads` is `0`, negative, or not an integer
- **THEN** the command exits with status 2 naming `--threads`, and no JVM starts

#### Scenario: Managed JVM argument
- **WHEN** a `--jvm-arg` sets the class path, the heap size, the direct memory size, or another option the package manages
- **THEN** the command exits with status 2 naming the argument and pointing to `--max-memory` for memory sizing, and no JVM starts

### Requirement: Output formats
`--output` SHALL select how `-c`/`-f` rows reach standard output: `table` (default) as aligned text with a header row and empty cells for nulls; `csv` as RFC 4180 CSV with a header row and empty fields for nulls; `json` as JSON Lines, one object per row keyed by column name with JSON `null` for nulls; `arrow` as one Arrow IPC stream.

#### Scenario: CSV output
- **WHEN** a query whose result has a string with a comma and a quote and a null is run with `--output csv`
- **THEN** standard output is the header row and the rows with the string quoted and the quote doubled, and the null as an empty field

#### Scenario: JSON output
- **WHEN** a query with `INT64`, `STRING`, and null values is run with `--output json`
- **THEN** each line parses as one JSON object with the column names as keys, integers as exact JSON numbers, and nulls as `null`

#### Scenario: JSON for types without a JSON form
- **WHEN** a result column has a type that JSON has no native form for, such as `DATE`
- **THEN** its values are written as the strings of their Arrow cast to string

#### Scenario: Arrow output
- **WHEN** a query is run with `--output arrow` and standard output is a pipe
- **THEN** standard output reads back with pyarrow as one IPC stream whose schema and rows equal `get_as_arrow()` of the same query

#### Scenario: Arrow output to a terminal
- **WHEN** `--output arrow` is given and standard output is a terminal
- **THEN** the command exits with status 2 before the JVM starts, stating that binary output needs a redirect

#### Scenario: Empty result
- **WHEN** a query returns no rows
- **THEN** `table` and `csv` print only the header, `json` prints nothing, and `arrow` writes a stream with the schema and no batches

### Requirement: Exit status and errors
A non-interactive run SHALL exit with status 0 on success, 1 when opening the database, running, or reading the query raises a package error, 2 for usage and option errors, and 130 when interrupted. A package error SHALL be printed to standard error as one line `<code>: <message>`, with no Python traceback.

#### Scenario: Query error
- **WHEN** `-c` is given a query with a syntax error
- **THEN** the command exits with status 1 and standard error is one line starting with `LBJ-client-parser: `

#### Scenario: Unsupported feature
- **WHEN** `-c` is given a query using an unsupported clause
- **THEN** the command exits with status 1 and standard error starts with that feature's stable diagnostic

#### Scenario: Interrupt
- **WHEN** SIGINT arrives while a `-c` query runs
- **THEN** the query is cancelled, nothing more is written to standard output, and the command exits with status 130

### Requirement: Minimal REPL
Without `-c`/`-f` the command SHALL read queries from standard input until end of input or `:quit`. A query SHALL end at a line whose text ends with `;`. Each query's rows SHALL be printed in the selected output format, other than `arrow`; a failing query SHALL print its error line and the REPL SHALL continue. Ctrl-C SHALL cancel a running query or discard a partly typed one and return to the prompt.

#### Scenario: Two queries and quit
- **WHEN** standard input holds two supported queries, each ending with `;`, then `:quit`
- **THEN** both results are printed in order and the command exits with status 0

#### Scenario: Error does not end the REPL
- **WHEN** a query with a syntax error is followed by a supported query
- **THEN** the error line is printed, the second query's rows are printed, and the exit status at end of input is 0

#### Scenario: Multi-line query
- **WHEN** a query spans three lines and only the last ends with `;`
- **THEN** the three lines run as one query

#### Scenario: REPL rejects arrow output
- **WHEN** the REPL is started with `--output arrow`
- **THEN** the command exits with status 2 before the JVM starts

### Requirement: TUI mode
`--tui` SHALL start the interactive terminal application on the database instead of the REPL. It SHALL be mutually exclusive with `-c` and `-f` and SHALL NOT be combined with `--output`. The command SHALL exit with status 0 when the user quits, 1 when opening the database fails, with the error line printed before the interface starts, and 2 for usage and option errors.

#### Scenario: Start and quit
- **WHEN** `ladybug4j DB --tui` is run on a committed fixture database in a terminal and the quit key is pressed
- **THEN** the interface starts on that database, and the command exits with status 0

#### Scenario: Combined with a query
- **WHEN** `--tui` is given together with `-c` or `-f`
- **THEN** the command exits with status 2 and a usage message, and no JVM starts

#### Scenario: Combined with an output format
- **WHEN** `--tui` is given together with `--output`
- **THEN** the command exits with status 2 naming `--output`, and no JVM starts

#### Scenario: Database cannot be opened
- **WHEN** `ladybug4j MISSING --tui` is run with a path that is not a database
- **THEN** the command prints the opening error as one `<code>: <message>` line to standard error and exits with status 1 without drawing the interface

### Requirement: TUI extra missing
When the `tui` extra is not installed, `--tui` SHALL fail before the JVM starts with exit status 2 and one error line `LBJ-python-optional-dependency: <message>` that names the extra and how to install it.

#### Scenario: Textual absent
- **WHEN** `ladybug4j DB --tui` is run in an environment without Textual
- **THEN** standard error is one line starting with `LBJ-python-optional-dependency: ` that contains `ladybug4j[tui]`, the exit status is 2, and no JVM starts

### Requirement: Row cap option
`--max-rows` SHALL set the most rows the TUI reads of one result. It SHALL accept a positive integer, by default 10,000. It applies only with `--tui`; given without `--tui`, or with a value that is not a positive integer, the command SHALL exit with status 2 naming `--max-rows` before the JVM starts.

#### Scenario: Value reaches the TUI
- **WHEN** the command runs with `--tui --max-rows 500`
- **THEN** the TUI reads at most 500 rows of each result

#### Scenario: Without --tui
- **WHEN** `--max-rows 500` is given with `-c`
- **THEN** the command exits with status 2 stating that `--max-rows` applies only to `--tui`, and no JVM starts

#### Scenario: Invalid value
- **WHEN** `--max-rows` is `0`, negative, or not an integer
- **THEN** the command exits with status 2 naming `--max-rows`, and no JVM starts

### Requirement: TUI console script
The package SHALL also install a console command `ladybug4j-tui` with the form `ladybug4j-tui DB_PATH [options]`, which behaves exactly as `ladybug4j DB_PATH --tui [options]`, including option validation, `--help`, and exit statuses.

#### Scenario: Same as --tui
- **WHEN** `ladybug4j-tui DB --max-rows 500` is run
- **THEN** the TUI starts on `DB` with a row cap of 500, as `ladybug4j DB --tui --max-rows 500` does

#### Scenario: Query options rejected
- **WHEN** `ladybug4j-tui DB -c QUERY` is run
- **THEN** the command exits with status 2 and a usage message, and no JVM starts

### Requirement: One-file TUI executable
A `make python-tui` target SHALL build a one-file executable `ladybug4j-tui`, packed like `ladybug4j-cli` with the package, its locked Python dependencies including the `tui` extra, a Python interpreter, and a trimmed Java runtime, so it runs without an installed Python or JDK.

#### Scenario: Executable starts the TUI
- **WHEN** `make python-tui` has built the executable and it is run in a terminal on a committed fixture database and then quit
- **THEN** the interface starts without `JAVA_HOME` set and the executable exits with status 0

#### Scenario: Executable help
- **WHEN** the built executable is run with `--help`
- **THEN** it prints the TUI's options with their help text and exits with status 0 without starting a JVM

### Requirement: Node and relationship values in text output
The `table` and `csv` output formats SHALL write a node or relationship value in the same one-line native shell form as the TUI grid, recognized from the Arrow field metadata. `json` SHALL write it as an object keyed by field name, and `arrow` SHALL write the struct unchanged.

#### Scenario: Node value as CSV
- **WHEN** `MATCH (n:P) RETURN n ORDER BY n.id LIMIT 2` is run with `--output csv`
- **THEN** each data line holds one field whose unquoted text equals the native `v0.22.1` shell text of that node, as native's `-m csv` output prints it

#### Scenario: Node value as JSON
- **WHEN** the same query is run with `--output json`
- **THEN** each line's `n` is an object with keys `_ID`, `_LABEL` and the property names, with `null` for null properties

### Requirement: Path values in text output
The `table` and `csv` output formats SHALL write a path value or graph list in the same one-line native shell form as the TUI grid, recognized from the Arrow field metadata. `json` SHALL write a path as an object with keys `_NODES` and `_RELS` holding arrays of value objects, and `arrow` SHALL write the struct unchanged.

#### Scenario: Path as CSV
- **WHEN** a query returning a path value is run with `--output csv`
- **THEN** each data line's path field has unquoted text equal to the native `v0.22.1` shell text of that path, as native's `-m csv` output prints it

#### Scenario: Path as JSON
- **WHEN** the same query is run with `--output json`
- **THEN** each line's path is an object with keys `_NODES` and `_RELS`, whose elements are objects keyed by field name with `null` for null fields

### Requirement: Timestamp fields in graph value text
In the one-line native shell form of a node, relationship or path value, a field of a timestamp type SHALL be written as native `v0.22.1`'s value text: `YYYY-MM-DD HH:MM:SS`, a fraction only when the microseconds are non-zero with trailing zeros removed, the BC form for years before 1, and `+00` after a `TIMESTAMP_TZ` value. The text SHALL be computed from the exported integer value, so that every stored value prints, including years outside 1–9999 and nanoseconds.

#### Scenario: Node with timestamps as CSV
- **WHEN** `MATCH (n:T) RETURN n` is run with `--output csv` over a node whose `TIMESTAMP` field holds 2020-01-01 00:00:00.5 and whose `TIMESTAMP_TZ` field holds the epoch
- **THEN** the node text contains `2020-01-01 00:00:00.5` and `1970-01-01 00:00:00+00`, equal to native's `-m csv` output for the same row

#### Scenario: Values datetime cannot hold
- **WHEN** a node's `TIMESTAMP_NS` field holds 1500 and its `TIMESTAMP` field holds a value in the year 0
- **THEN** the node text contains `1970-01-01 00:00:00.000001` and `0001-01-01 (BC) 00:00:00`, as native prints them

### Requirement: Interval text output
The CLI and TUI SHALL print an `INTERVAL` value, at the top level and inside lists, structs, maps, unions, nodes, relationships and paths, as native `v0.22.1` value text.

#### Scenario: Top-level text
- **WHEN** `RETURN interval('1 year 2 mons 3 days 04:05:06.5') AS i` runs with `--output csv`
- **THEN** the cell is `1 year 2 months 3 days 04:05:06.5`, equal to native's `-m csv` output

#### Scenario: Interval field of a node
- **WHEN** `MATCH (n:T) RETURN n` runs with `--output csv` over a node with an `INTERVAL` field
- **THEN** the node text contains the field's native interval text

### Requirement: Spill options
`--spill-dir` SHALL set the database's spill directory and so turn spilling on; without it spilling SHALL be off. The directory SHALL be an existing writable directory or creatable, and the engine SHALL create it when the database opens. `--max-spill` SHALL set the spill quota and SHALL be accepted only together with `--spill-dir`. `--help` SHALL say, in words for people, that the directory holds temporary files used when a query needs more memory than allowed and that spilling is off without it, and that the quota limits the disk space those files may use.

#### Scenario: Spill options reach the database
- **WHEN** the command runs a query with `--spill-dir` naming a writable directory and `--max-spill 1G`
- **THEN** the database opens with that spill directory and a quota of 1,073,741,824 bytes, and the directory holds no spill file after the command exits

#### Scenario: Spill directory is a file
- **WHEN** `--spill-dir` names an existing regular file
- **THEN** the command exits with status 2 naming `--spill-dir`, and no JVM starts

#### Scenario: Quota without a directory
- **WHEN** `--max-spill 1G` is given without `--spill-dir`
- **THEN** the command exits with status 2 naming both options, and no JVM starts
