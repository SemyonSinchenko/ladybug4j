# tui Specification

## Purpose

The interactive terminal application of the `ladybug4j` Python package: its layout, how it runs and cancels queries without blocking the interface, how it caps and displays results, and how it keeps result memory bounded, all built on the public Python API only.

## Requirements

### Requirement: Built on the public API only
The TUI SHALL use only the public `ladybug4j` API, Textual, pyarrow, and Pygments. No TUI module SHALL import `ladybug4j._bridge`, any other private `ladybug4j` module, `jpype`, or a Java package. A pytest architecture check SHALL enforce this.

#### Scenario: Real tree passes
- **WHEN** the architecture check runs over the package
- **THEN** it reports no violation in the TUI modules

#### Scenario: Planted private import fails
- **WHEN** a copy of the package has `from ladybug4j import _bridge`, `import jpype`, or `from .. import _jvm` added to a TUI module
- **THEN** the architecture check reports exactly that module and line

### Requirement: Layout
The TUI SHALL show a Cypher editor, a results area below it, and one status bar at the bottom. The editor SHALL have focus at start. The key bindings to run, cancel, browse history, and quit SHALL be shown in a footer.

#### Scenario: Start screen
- **WHEN** the TUI starts on a committed fixture database
- **THEN** the editor has focus and is empty, the results area is empty, the status bar shows the idle state and the memory summary, and the footer names the run, cancel, history, and quit keys

### Requirement: Cypher syntax highlighting
The editor SHALL highlight Cypher keywords, string literals, numbers, and comments with distinct styles while the user types. Highlighting is presentation only and SHALL NOT change the text sent to the engine.

#### Scenario: Token classes are styled
- **WHEN** the editor holds `MATCH (p:Person) WHERE p.name = 'x' RETURN p.age + 1 // note`
- **THEN** `MATCH`, `WHERE`, and `RETURN` carry the keyword style, `'x'` the string style, `1` the number style, and `// note` the comment style

### Requirement: Multi-statement buffers
The editor buffer SHALL accept several statements separated by `;`. A `;` inside a string literal or a comment SHALL NOT separate statements. The run key SHALL run the selected text if a selection exists, otherwise the statement that contains the cursor, sent without its terminating `;` and surrounding whitespace.

#### Scenario: Statement at the cursor
- **WHEN** the buffer holds `RETURN 1;` on line 1 and `RETURN 2;` on line 2, the cursor is on line 2, and the run key is pressed
- **THEN** exactly `RETURN 2` is executed and its result is shown

#### Scenario: Semicolon inside a string
- **WHEN** the buffer holds `RETURN 'a;b' AS s;` and the run key is pressed with the cursor inside the string
- **THEN** `RETURN 'a;b' AS s` is executed as one statement

#### Scenario: Selection wins
- **WHEN** text spanning part of one statement is selected and the run key is pressed
- **THEN** exactly the selected text is executed

#### Scenario: Empty statement
- **WHEN** the cursor is in a statement that holds only whitespace or comments and the run key is pressed
- **THEN** nothing is executed, and the status bar says there is nothing to run

### Requirement: Query history
Every statement the TUI executes SHALL be appended to a history unless it equals the latest entry. History keys SHALL replace the editor buffer with the previous or next entry. The history SHALL persist in `$XDG_STATE_HOME/ladybug4j/tui-history` (default `~/.local/state/ladybug4j/tui-history`), keep at most the latest 1,000 entries, and a failure to read or write it SHALL be logged and SHALL NOT stop the TUI.

#### Scenario: Recall the previous statement
- **WHEN** `RETURN 1` and then `RETURN 2` are run and the previous-history key is pressed twice
- **THEN** the editor holds `RETURN 1`

#### Scenario: History survives a restart
- **WHEN** a statement is run, the TUI is quit, and the TUI is started again with the same state directory
- **THEN** the previous-history key recalls that statement

#### Scenario: Unwritable history
- **WHEN** the history file cannot be written
- **THEN** the query runs and is shown as usual, and the failure is recorded in the package log

### Requirement: Queries run off the interface thread
The TUI SHALL execute queries and read their results on a worker thread, so the interface keeps handling keys and redrawing while a query runs. At most one query SHALL run at a time; the run key SHALL be ignored, with a status message, while a query runs.

#### Scenario: Interface stays responsive
- **WHEN** a query that blocks in the engine for several seconds is running
- **THEN** typing into the editor changes its text and the status bar's elapsed time advances

#### Scenario: Second run while running
- **WHEN** the run key is pressed while a query runs
- **THEN** no second query starts, and the status bar says a query is already running

### Requirement: Cancellation
`Esc` SHALL cancel the running query. `Ctrl+C` SHALL cancel the running query, and when no query runs it SHALL keep the editor's copy behavior. Cancelling SHALL interrupt the TUI's connection, close the query's result, and leave the TUI usable. The status bar SHALL show that the query was cancelled and after how long.

#### Scenario: Cancel during execution
- **WHEN** a query that blocks in the engine is running and `Esc` is pressed
- **THEN** the status bar shows the query as cancelled, the results area shows no rows of it, no `CLIENT_RESULTS` holder of it remains, and a following supported query runs and shows its rows

#### Scenario: Ctrl+C cancels
- **WHEN** a query is running and `Ctrl+C` is pressed
- **THEN** the query is cancelled exactly as with `Esc`, and the TUI does not quit

#### Scenario: Cancel with nothing running
- **WHEN** `Esc` is pressed while no query runs
- **THEN** nothing changes and the shown result stays

### Requirement: Row cap
The TUI SHALL read at most `max_rows` rows of a result (by default 10,000; set by `--max-rows`). When the cap is reached before the stream ended, the TUI SHALL close the result, which cancels the rest of the query, show exactly the first `max_rows` rows, and state in the status bar that only the first `max_rows` rows were read.

#### Scenario: Unbounded query
- **WHEN** a query on a committed fixture whose result has 131,080 rows is run with `max_rows` 10,000
- **THEN** the grid holds exactly the stream's first 10,000 rows, the status bar says the result was cut at 10,000 rows, the query's result is closed, and no `CLIENT_RESULTS` holder of it remains once the result is replaced

#### Scenario: Result below the cap
- **WHEN** a query whose result has fewer rows than `max_rows` is run
- **THEN** every row is shown and the status bar shows the exact row count without a cut notice

### Requirement: Results grid over Arrow batches
The results area SHALL show the result's column names and rows in a scrollable grid that keeps the read Arrow batches as they are and converts only the cells being drawn into text. Rows SHALL appear as soon as the first batch is read. A null cell SHALL look different from an empty string.

#### Scenario: Rows across batches
- **WHEN** a result of several batches is shown and the grid is scrolled to the first row of the second batch
- **THEN** that row shows the values of the second batch's first row

#### Scenario: Only drawn cells become Python values
- **WHEN** a 10,000-row result is shown in a grid with room for 20 rows
- **THEN** the number of cells converted to text is bounded by the visible rows times the columns plus the rows sampled for column widths, not by the result's row count

#### Scenario: Null and empty string
- **WHEN** a result has a null `STRING` value and an empty `STRING` value
- **THEN** the two cells are displayed differently

#### Scenario: Empty result
- **WHEN** a query returns no rows
- **THEN** the grid shows the column names and no rows, and the status bar shows 0 rows

### Requirement: Error display
A query that fails SHALL show its error as `<code>: <message>` in the results area, with the message's lines kept, and the TUI SHALL stay usable with the editor text unchanged.

#### Scenario: Syntax error
- **WHEN** a statement with a syntax error is run
- **THEN** the results area shows text starting with `LBJ-client-parser: `, the status bar shows the failed state, and the next supported statement runs normally

#### Scenario: Unsupported feature
- **WHEN** a statement using an unsupported clause is run
- **THEN** the results area shows that feature's stable diagnostic code and message

### Requirement: Status bar
The status bar SHALL show the query state (idle, running, done, cancelled, failed), the elapsed time of the running or last query, the number of rows read, and a memory summary: the database's reserved bytes against its budget and the current bytes of the `CLIENT_RESULTS` pool, from `Database.memory_status()`. The memory summary SHALL refresh after every query and at least once a second while a query runs, without reading memory status on the interface thread.

#### Scenario: After a query
- **WHEN** a supported query finishes
- **THEN** the status bar shows the done state, the elapsed time, the exact row count, and a memory summary read after the query finished

#### Scenario: While running
- **WHEN** a query runs for more than two seconds
- **THEN** the elapsed time and the memory summary each change at least once during the run

### Requirement: Results are released when replaced
When a new query starts, the TUI SHALL close the previous result if it is still open and drop every batch it read, so the previous query's `CLIENT_RESULTS` bytes return. Quitting SHALL close the shown result, the TUI's connection, and the database the TUI opened.

#### Scenario: Repeated queries do not accumulate
- **WHEN** ten supported multi-batch queries are run one after another
- **THEN** after the tenth, the `CLIENT_RESULTS` holders belong to at most the latest query, and current `CLIENT_RESULTS` bytes do not exceed those of a single such query

#### Scenario: Quit releases everything
- **WHEN** the TUI is quit with a result shown
- **THEN** the result, the connection, and the database are closed, and the process's live-export count returns to its value before the TUI started
