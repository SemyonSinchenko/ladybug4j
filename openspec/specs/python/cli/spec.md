# cli Specification

## Purpose

The `ladybug4j` console command: how its options map onto JVM and engine settings, how it validates them before the JVM starts, and how it runs one query non-interactively or in a minimal REPL.

## Requirements

### Requirement: Console entry point
The package SHALL install a console command `ladybug4j` with the form `ladybug4j DB_PATH [options] [-c QUERY | -f FILE]`, also runnable as `python -m ladybug4j`. `-c` and `-f` SHALL be mutually exclusive. With neither, the command SHALL run the interactive REPL.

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
Every option SHALL be defined in one table in code that names its engine or JVM target and its help text for people, and `--help` SHALL be generated from that table. `--help` is written for people: it SHALL show what each option does, its accepted values, and its default where one applies, and SHALL NOT show engine or JVM targets. The options SHALL be `--max-memory`, `--threads`, `--codegen`, `--spill-dir`, `--max-spill`, `--log-dir`, `--log-level`, `--jvm-arg`, and `--output`.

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

### Requirement: Spill options are accepted without effect
`--spill-dir` and `--max-spill` SHALL be validated: the spill directory SHALL be an existing writable directory or creatable, and the quota SHALL be a valid size. Until spilling exists they SHALL have no effect on execution, and `--help` and the package log SHALL say so. They SHALL NOT create the directory.

#### Scenario: Valid spill options
- **WHEN** the command runs a query with `--spill-dir` naming a writable directory and `--max-spill 1G`
- **THEN** the query runs exactly as without the options, nothing is written to the directory, and the package log records that spilling options have no effect

#### Scenario: Spill directory is a file
- **WHEN** `--spill-dir` names an existing regular file
- **THEN** the command exits with status 2 naming `--spill-dir`, and no JVM starts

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
