# tui Specification

## Purpose

The interactive terminal application of the `ladybug4j` Python package: its layout, how it runs and cancels queries without blocking the interface, how it caps and displays results, and how it keeps result memory bounded, all built on the public Python API only.

## Requirements

### Requirement: Built on the public API only
The TUI SHALL use only the public `ladybug4j` API, Textual, pyarrow, and Pygments. No TUI module SHALL import `ladybug4j._bridge`, any other private `ladybug4j` module, `jpype`, or a Java package. A pytest architecture check SHALL enforce this.

#### Scenario: Planted private import fails
- **WHEN** the architecture check runs over the package, and over a copy with `from ladybug4j import _bridge`, `import jpype`, or `from .. import _jvm` added to a TUI module
- **THEN** it reports no violation for the real tree, and exactly that module and line for the copy

### Requirement: Layout and focus
The TUI SHALL show a Cypher editor, below it a tabbed area with the tabs Results, Explain, Profile, and Memory, a schema browser beside them hidden until opened, a status bar, and at the bottom one help line; the editor SHALL have focus at start. The focusable regions SHALL be the editor, the schema browser when shown, and the active tab's content; `F6` and `Shift+F6` SHALL move focus to the next and previous region in that order, without changing the editor text.

#### Scenario: Start screen
- **WHEN** the TUI starts on a committed fixture database
- **THEN** the editor has focus and is empty, the Results tab is active and empty, the schema browser is hidden, the status bar shows the idle state and the memory summary, and the help line shows the editor's keys

#### Scenario: Switch tabs
- **WHEN** `F7`, the next-tab key, is pressed four times
- **THEN** the active tab goes Explain, Profile, Memory, and back to Results, and the editor keeps its text and focus

#### Scenario: Cycle through regions
- **WHEN** the schema browser is shown, the editor has focus, and `F6` is pressed three times, and with the browser hidden `F6` is pressed twice
- **THEN** focus moves to the active tab's content, the schema browser, and back to the editor; with the browser hidden it skips it; the editor text is unchanged

### Requirement: Cypher syntax highlighting
The editor SHALL highlight Cypher keywords, string literals, numbers, and comments with distinct styles while the user types. Highlighting is presentation only and SHALL NOT change the text sent to the engine.

#### Scenario: Token classes are styled
- **WHEN** the editor holds `MATCH (p:Person) WHERE p.name = 'x' RETURN p.age + 1 // note`
- **THEN** `MATCH`, `WHERE`, and `RETURN` carry the keyword style, `'x'` the string style, `1` the number style, and `// note` the comment style

### Requirement: Multi-statement buffers
The editor buffer SHALL accept several statements separated by `;`. A `;` inside a string literal or a comment SHALL NOT separate statements. The run key SHALL run the selected text if a selection exists, otherwise the statement that contains the cursor, sent without its terminating `;` and surrounding whitespace.

#### Scenario: Statement at the cursor
- **WHEN** the buffer holds `RETURN 1;` on line 1 and `RETURN 'a;b' AS s;` on line 2, and the run key is pressed with the cursor on line 2
- **THEN** exactly `RETURN 'a;b' AS s` is executed as one statement and its result is shown

#### Scenario: Selection wins
- **WHEN** text spanning part of one statement is selected and the run key is pressed
- **THEN** exactly the selected text is executed

#### Scenario: Empty statement
- **WHEN** the cursor is in a statement that holds only whitespace or comments and the run key is pressed
- **THEN** nothing is executed, and the status bar says there is nothing to run

### Requirement: Query history
Every executed statement SHALL be appended to a history unless it equals the latest entry, kept in `$XDG_STATE_HOME/ladybug4j/tui-history` (default `~/.local/state/ladybug4j/tui-history`) up to the latest 1,000 entries; a file failure is logged and SHALL NOT stop the TUI. `Alt+P`/`Alt+N` (and `Up`/`Ctrl+P` on the first line, `Down`/`Ctrl+N` on the last) SHALL recall the previous or next entry; past the latest entry the unsaved buffer returns.

#### Scenario: Recall the previous statement
- **WHEN** `RETURN 1` and then `RETURN 2` are run and the previous-history key is pressed twice
- **THEN** the editor holds `RETURN 1`

#### Scenario: Up moves within a multi-line buffer first
- **WHEN** the editor holds three lines with the cursor on line 3, `RETURN 1` was run before, and `Ctrl+P` is pressed three times
- **THEN** the first two presses move the cursor to lines 2 and 1 without changing the text, and the third replaces the buffer with `RETURN 1`

#### Scenario: The unsaved buffer comes back
- **WHEN** the editor holds the unsaved text `MATCH (n)`, `Alt+P` recalls an entry, and `Alt+N` is pressed
- **THEN** the editor holds `MATCH (n)` again

#### Scenario: History file
- **WHEN** a statement is run, the TUI is quit and started again with the same state directory, and in another run the history file cannot be written
- **THEN** the previous-history key recalls that statement; the unwritable run shows its query as usual and records the failure in the package log

### Requirement: Queries run off the interface thread
The TUI SHALL execute queries and read their results on a worker thread, so the interface keeps handling keys and redrawing while a query runs. At most one query SHALL run at a time; the run key SHALL be ignored, with a status message, while a query runs.

#### Scenario: Interface stays responsive
- **WHEN** a query that blocks in the engine for several seconds is running
- **THEN** typing into the editor changes its text and the status bar's elapsed time advances

#### Scenario: Second run while running
- **WHEN** the run key is pressed while a query runs
- **THEN** no second query starts, and the status bar says a query is already running

### Requirement: Cancellation
`Esc` SHALL cancel the running query. `Ctrl+C` SHALL cancel the running query, and when no query runs it SHALL keep the editor's copy behavior. Cancelling SHALL interrupt the TUI's connection, close the query's result, and leave the TUI usable. The status bar SHALL show that the query was cancelled and after how long. `Esc` SHALL also close an open completion menu.

#### Scenario: Cancel during execution
- **WHEN** a query that blocks in the engine is running and `Esc` is pressed
- **THEN** the status bar shows the query as cancelled, the results area shows no rows of it, no `CLIENT_RESULTS` holder of it remains, and a following supported query runs and shows its rows

#### Scenario: Ctrl+C cancels
- **WHEN** a query is running and `Ctrl+C` is pressed
- **THEN** the query is cancelled exactly as with `Esc`, and the TUI does not quit

#### Scenario: Esc with nothing running
- **WHEN** `Esc` is pressed while no query runs, with no completion menu open and with one open
- **THEN** nothing changes in the first case; the menu closes in the second; the editor text and the shown result stay

### Requirement: Row cap
The TUI SHALL read at most `max_rows` rows of a result (by default 10,000; set by `--max-rows`). When the cap is reached before the stream ended, the TUI SHALL close the result, which cancels the rest of the query, show exactly the first `max_rows` rows, and state in the status bar that only the first `max_rows` rows were read.

#### Scenario: Unbounded query
- **WHEN** a query on a committed fixture whose result has 131,080 rows is run with `max_rows` 10,000
- **THEN** the grid holds exactly the stream's first 10,000 rows, the status bar says the result was cut at 10,000 rows, the query's result is closed, and no `CLIENT_RESULTS` holder of it remains once the result is replaced

#### Scenario: Result below the cap
- **WHEN** a query whose result has fewer rows than `max_rows` is run
- **THEN** every row is shown and the status bar shows the exact row count without a cut notice

### Requirement: Results grid and error display
The results area SHALL show the result's column names and rows in a scrollable grid that keeps the read Arrow batches as they are and converts only the cells being drawn into text, showing rows as soon as the first batch is read, a null cell differently from an empty string. A failing query SHALL show its error as `<code>: <message>` there, with the message's lines kept, and the TUI SHALL stay usable with the editor text unchanged.

#### Scenario: Rows across batches
- **WHEN** a result of several batches is shown and the grid is scrolled to the first row of the second batch
- **THEN** that row shows the values of the second batch's first row

#### Scenario: Only drawn cells become Python values
- **WHEN** a 10,000-row result is shown in a grid with room for 20 rows
- **THEN** the number of cells converted to text is bounded by the visible rows times the columns plus the rows sampled for column widths, not by the result's row count

#### Scenario: Null, empty string, and empty result
- **WHEN** a result has a null `STRING` value and an empty `STRING` value, and a query returns no rows
- **THEN** the two cells are displayed differently, and the empty result shows the column names, no rows, and 0 rows in the status bar

#### Scenario: Syntax error and unsupported feature
- **WHEN** a statement with a syntax error is run, and a statement using an unsupported clause
- **THEN** the results area shows text starting with `LBJ-client-parser: `, or that feature's stable diagnostic code and message, the status bar shows the failed state, and the next supported statement runs normally

### Requirement: Status bar
The status bar SHALL show the query state (idle, running, done, cancelled, failed), the elapsed time of the running or last query, the number of rows read, and a memory summary: the database's reserved bytes against its budget and the current bytes of the `CLIENT_RESULTS` pool, from `Database.memory_status()`. The memory summary SHALL refresh after every query and at least once a second while a query runs, without reading memory status on the interface thread.

#### Scenario: After a query
- **WHEN** a supported query finishes
- **THEN** the status bar shows the done state, the elapsed time, the exact row count, and a memory summary read after the query finished

#### Scenario: While running
- **WHEN** a query runs for more than two seconds
- **THEN** the elapsed time and the memory summary each change at least once during the run

### Requirement: Results are released when replaced
When a new query starts, or the close-result key is pressed with no query running, the TUI SHALL close the shown result and drop its batches, so its `CLIENT_RESULTS` bytes return; the key also clears the grid and refreshes the memory views. Side tables (catalog, completion, explain, profile, memory status) SHALL be converted and released on the worker that read them, so the only holder kept is the shown result. Quitting SHALL close the result, the connection, and the database.

#### Scenario: Repeated queries do not accumulate
- **WHEN** ten supported multi-batch queries are run one after another
- **THEN** after every run, the `CLIENT_RESULTS` holders belong to at most the latest query, and current `CLIENT_RESULTS` bytes do not exceed those of the same query read to its end

#### Scenario: Release the pinned result
- **WHEN** a multi-batch query finished with its rows shown and the close-result key is pressed, after the schema browser, a completion menu, and the Explain, Profile and Memory tabs were each shown
- **THEN** the grid is empty, and the next memory refresh lists no `CLIENT_RESULTS` holder and shows current `CLIENT_RESULTS` bytes at their value before the query

#### Scenario: Close while running
- **WHEN** a query runs and the close-result key is pressed
- **THEN** the query keeps running, and the status bar says a query is running

#### Scenario: Quit releases everything
- **WHEN** the TUI is quit with a result shown
- **THEN** the result, the connection, and the database are closed, and the process's live-export count returns to its value before the TUI started

### Requirement: Completion while typing
Once typing pauses, the TUI SHALL request completions for the statement at the cursor from `Database.completions`, off the interface thread, and show the candidates with their kinds in a menu at the cursor; a completion key requests them at once, and without candidates the menu stays closed. Candidates SHALL be shown only if the editor text and cursor are still those of the request; a newer request supersedes an older one, whose candidates are never shown.

#### Scenario: Label and keyword candidates
- **WHEN** `MATCH (n:Per` is typed on the committed benchmark fixture database and typing pauses, and in a buffer holding `RETURN 1;` on line 1 `MATCH (n) RET` is typed on line 2
- **THEN** a completion menu opens at the cursor listing `Person` as a label, and then the keyword `RETURN`

#### Scenario: No candidates
- **WHEN** the word at the cursor matches no candidate
- **THEN** no menu is shown and the editor keeps focus

#### Scenario: Fast typing and changed text
- **WHEN** several characters are typed faster than the pause, and the editor text changes after a request was issued and before its candidates arrive
- **THEN** at most one request is issued, for the text after the last character, and the outdated candidates are not shown

### Requirement: Completion insertion
In the open completion menu, `Up` and `Down` SHALL move the selection, and `Tab` or `Enter` SHALL replace the partial word, from the candidate's replace start up to the cursor, with the selected candidate, put the cursor after it, and close the menu. Text outside the replaced word SHALL be unchanged.

#### Scenario: Insert a label or keyword
- **WHEN** the menu for `MATCH (n:Per` lists `Person` and `Tab` is pressed with it selected, and with line 1 `MATCH (n) RET` (cursor after `RET`) and line 2 `RETURN 2;` the keyword `RETURN` is inserted
- **THEN** the editor holds `MATCH (n:Person` with the cursor at its end; then line 1 holds `MATCH (n) RETURN` and line 2 is unchanged

#### Scenario: Select another candidate
- **WHEN** the menu lists several candidates and `Down` and then `Enter` are pressed
- **THEN** the second candidate is inserted, and no line break is added

### Requirement: Schema browser
A schema key SHALL show or hide a schema browser built from `Database.catalog()`, read once off the interface thread. It SHALL list node tables and relationship tables as separate groups, each table with its properties, and each property with its type, a primary-key mark, an unsupported-type mark when its support level is not supported, and its index mode (`NATIVE`, `REBUILT`, or `SCAN`) when it has an index. Selecting a table or property SHALL insert its name at the editor cursor.

#### Scenario: Navigate the schema
- **WHEN** the schema browser is opened on the committed benchmark fixture database and the user expands the node table `Person`
- **THEN** its properties are listed with their types, its primary-key property shows the primary-key mark and the index mode that `Database.catalog()` reports, and every relationship table is listed in the relationship group and none in the node group

#### Scenario: Insert a name
- **WHEN** the property `firstName` of `Person` is selected in the schema browser
- **THEN** `firstName` is inserted at the editor cursor and the editor has focus

#### Scenario: Hide and show
- **WHEN** the schema key is pressed twice
- **THEN** the browser is shown and then hidden, and the editor has focus again

### Requirement: Explain pane
An explain key SHALL show the physical plan, and a codegen key the code generation report, of the statement the run key would run, using `Connection.explain`, off the interface thread, in the Explain tab, which becomes active. The pane SHALL name which of the two it shows. A failure SHALL be shown in the pane as `<code>: <message>`. Explaining SHALL NOT change the shown result or the query state.

#### Scenario: Physical plan and code generation report
- **WHEN** a supported statement is in the editor and the explain key, then the codegen key, is pressed
- **THEN** the Explain tab is active and shows, line by line, the text `Connection.explain` returns for that statement, and then the text with `codegen=True`

#### Scenario: Explain error
- **WHEN** the explain key is pressed for a statement with a syntax error
- **THEN** the Explain tab shows text starting with `LBJ-client-parser: `, and the shown result and the status bar's query state are unchanged

#### Scenario: Nothing to explain
- **WHEN** the explain key is pressed with only whitespace or comments at the cursor
- **THEN** nothing is explained, and the status bar says there is nothing to explain

### Requirement: Profile pane
The TUI SHALL execute every query with its profile kept, and the Profile tab SHALL show the profile of the last query that was read to its end: the time to its first batch and its total time as measured by the TUI, per pipeline its wall time, CPU time, workers, and memory high-water mark, and per operator its name, time, and output rows, plus every other metric that is non-zero for some operator. For a query that was cut, cancelled, or failed, the tab SHALL say that there is no profile and why.

#### Scenario: Profile after a query
- **WHEN** a supported query finishes and the Profile tab is opened
- **THEN** it lists every operator name of the query's profile with its time and output rows, and a line for every pipeline

#### Scenario: No profile
- **WHEN** a query is cut at the row cap, and a statement fails
- **THEN** the Profile tab says there is no profile because the result was not read to its end, and then no longer shows the previous profile and says that the last query failed

### Requirement: Memory pane
The Memory tab SHALL show, from `Database.memory_status()`, the budget, the per-query limit, and the reserved bytes, the bytes all databases of the process reserve from the memory they share with the number of those databases, each memory pool's current, high-water, and share bytes, and every holder of the `CLIENT_RESULTS` pool with its bytes. The status bar's memory summary SHALL show the database's own reserved bytes and budget, not the shared ones. It SHALL refresh whenever the status bar's memory summary refreshes and when the tab is opened.

#### Scenario: Pools and holders
- **WHEN** a multi-batch query finished with its rows shown and the Memory tab is opened
- **THEN** it shows a row for every pool of the memory-status table with current and high-water bytes, and lists the shown result's `CLIENT_RESULTS` holder with its bytes

#### Scenario: Shared memory
- **WHEN** the memory-status table has `BUDGET` rows named `shared` for two databases
- **THEN** the tab shows a line `shared by 2 databases: <reserved> / <shared budget>` under the budget line, and the status bar's summary still shows the database's own budget

### Requirement: Context help line
The help line SHALL show the most common keys of the region that has focus, or of the completion menu while it is open, as `<description>: <key>` entries in a fixed order. It SHALL always end with the entry that opens the key map. When the entries do not fit the width, the help line SHALL drop entries from the end of the region's list and keep the key-map entry.

#### Scenario: Follows focus
- **WHEN** focus moves from the editor to the schema browser, and the completion menu opens and closes in the editor
- **THEN** the help line changes from the editor's keys (run, cancel) to the browser's keys (expand, insert), shows the menu's keys to move, insert and close while it is open, and returns to the editor's keys

#### Scenario: Narrow terminal
- **WHEN** the TUI runs 60 columns wide with the editor focused
- **THEN** the help line fits in one line and still ends with the key-map entry

### Requirement: Key map
`F1` in every region, and `?` in every region except the editor, where `?` is typed as text, SHALL open a key map over the TUI. The key map SHALL list every key of the region that had focus, then every key that works everywhere, each with a description, and SHALL be closed by `Esc`, `q`, `?`, or `F1` without any other effect. While it is open no other key SHALL act on the TUI.

#### Scenario: Open from the results
- **WHEN** the results grid has focus and `?` is pressed
- **THEN** the key map opens and lists the grid's scroll keys first, then the keys that work everywhere, including run, cancel, and quit

#### Scenario: Question mark in the editor
- **WHEN** the editor has focus and `?` is typed
- **THEN** `?` is inserted into the editor text and no key map opens

#### Scenario: Close without effect
- **WHEN** the key map is open while a query runs and `Esc` is pressed
- **THEN** the key map closes, the query keeps running, and focus returns to the region that had it

#### Scenario: Every key is listed
- **WHEN** the key map is opened from each region in turn
- **THEN** every key binding of the TUI that can act in that region appears in its key map with a description

### Requirement: Emacs-style keys
The TUI SHALL accept the emacs-style keys listed in the scenarios as alternatives, each behaving exactly like its counterpart key or editing action: in the editor for movement and editing, and in the completion menu, results grid, schema browser, Explain, Profile, and Memory panes, and key map for navigation. Consecutive kills SHALL join into one killed text. The key map and help line SHALL list each alternative next to its main key.

#### Scenario: Editor movement bindings
- **WHEN** one of these keys is pressed in the editor: `Ctrl+F`/`Ctrl+B`, `Alt+F`/`Alt+B`, `Ctrl+P`/`Ctrl+N`, `Ctrl+A`/`Ctrl+E`, `Alt+<`/`Alt+>`
- **THEN** the cursor moves exactly as with, in order, `Right`/`Left`, one word right/left (`Ctrl+Right`/`Ctrl+Left`), `Up`/`Down`, `Home`/`End` (line start/end), `Ctrl+Home`/`Ctrl+End` (buffer start/end)

#### Scenario: Editor editing bindings
- **WHEN** one of these keys is pressed in the editor
- **THEN** `Ctrl+D`/`Ctrl+H` delete the character right/left of the cursor, `Ctrl+K` kills to the line end, `Ctrl+U` kills to the line start, `Ctrl+W` and `Alt+Backspace` kill the word left, `Alt+D` kills the word right, `Ctrl+Y` inserts the last killed text, `Ctrl+T` swaps the two characters at the cursor, `Ctrl+_` undoes, and `Ctrl+G` acts as `Esc`

#### Scenario: Navigation bindings outside the editor
- **WHEN** the completion menu, results grid, schema browser, Explain, Profile, or Memory pane, or the key map has focus
- **THEN** `Ctrl+N`/`Ctrl+P` act as `Down`/`Up` and `Alt+<`/`Alt+>` as top/bottom, and in the results grid and the panes `Ctrl+F`/`Ctrl+B` also act as `Right`/`Left` and `Ctrl+V`/`Alt+V` as page down/up

#### Scenario: Movement examples
- **WHEN** the editor holds `MATCH (person)` with the cursor at the start and `Alt+F`, `Ctrl+F`, `Ctrl+F` are pressed, and inside line 2 of a three-line buffer `Ctrl+E`, `Alt+>`, `Alt+<` are pressed
- **THEN** the cursor is where `Ctrl+Right`, `Right`, `Right` would put it; then at the end of line 2, at the end of the buffer, and at its start

#### Scenario: Kill, yank and transpose
- **WHEN** `Ctrl+K` is pressed in `RETURN 1 AS x` after `RETURN 1` and `Ctrl+Y` at the start; `Ctrl+W` twice at the end of `RETURN a b` then `Ctrl+Y`; and `Ctrl+T` in `RETRUN` between `R` and `U`
- **THEN** the editor holds ` AS xRETURN 1`, then `RETURN a b` again, then `RETURN`

#### Scenario: Menu and grid navigation
- **WHEN** the completion menu lists several candidates and `Ctrl+N` then `Tab` is pressed, `Ctrl+G` is pressed with the menu open, and the results grid of a 10,000-row result receives `Ctrl+V`, `Alt+>`, `Alt+<`
- **THEN** the second candidate is inserted, `Ctrl+G` closes the menu exactly as `Esc`, and the grid scrolls one page down, to the last row, and to the first row

#### Scenario: Listed together
- **WHEN** the key map is opened from the results grid
- **THEN** the line for moving down names both `down` and `ctrl+n`

### Requirement: Graph and interval cells
A grid cell of a node, relationship, path, or graph-list value, and of a timestamp or `INTERVAL` value at any depth, SHALL show one line of text as python/embedding "Value text rendering" defines. The TUI SHALL recognize graph value columns from the result's Arrow field metadata only, through the public Python API.

#### Scenario: Graph value cells
- **WHEN** `MATCH (a:P)-[r:KNOWS]->(b:P) RETURN a, r LIMIT 1` and `MATCH p = (a:P)-[:KNOWS*1..1]->(b:P) RETURN p LIMIT 1` are shown in the grid
- **THEN** the `a` cell reads `{_ID: <table>:<offset>, _LABEL: P, ...}` without its null properties, the `r` cell `(<src>)-{_LABEL: KNOWS, _ID: <table>:<offset>, ...}->(<dst>)`, and the `p` cell `{_NODES: [{_ID: ...},{_ID: ...}], _RELS: [(<src>)-{_LABEL: KNOWS, _ID: ...}->(<dst>)]}`, each equal to the native shell text of the same row

#### Scenario: Plain structs keep their form
- **WHEN** a STRUCT value with fields `_ID` and `_LABEL` but without the graph value metadata is shown
- **THEN** its cell keeps the existing struct text
