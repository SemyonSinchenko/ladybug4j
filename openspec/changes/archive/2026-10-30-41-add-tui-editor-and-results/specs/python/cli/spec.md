# Spec Delta

## ADDED Requirements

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

## MODIFIED Requirements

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
