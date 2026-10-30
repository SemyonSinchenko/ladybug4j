# Spec Delta

## MODIFIED Requirements

### Requirement: Layout
The TUI SHALL show a Cypher editor, below it a tabbed area with the tabs Results, Explain, Profile, and Memory, a schema browser beside them that is hidden until opened, a status bar, and at the very bottom one help line. The editor SHALL have focus at start.

#### Scenario: Start screen
- **WHEN** the TUI starts on a committed fixture database
- **THEN** the editor has focus and is empty, the Results tab is active and empty, the schema browser is hidden, the status bar shows the idle state and the memory summary, and the help line shows the editor's keys

#### Scenario: Switch tabs
- **WHEN** `F7`, the next-tab key, is pressed four times
- **THEN** the active tab goes Explain, Profile, Memory, and back to Results, and the editor keeps its text and focus

### Requirement: Cancellation
`Esc` SHALL cancel the running query. `Ctrl+C` SHALL cancel the running query, and when no query runs it SHALL keep the editor's copy behavior. Cancelling SHALL interrupt the TUI's connection, close the query's result, and leave the TUI usable. The status bar SHALL show that the query was cancelled and after how long. `Esc` SHALL also close an open completion menu.

#### Scenario: Cancel during execution
- **WHEN** a query that blocks in the engine is running and `Esc` is pressed
- **THEN** the status bar shows the query as cancelled, the results area shows no rows of it, no `CLIENT_RESULTS` holder of it remains, and a following supported query runs and shows its rows

#### Scenario: Ctrl+C cancels
- **WHEN** a query is running and `Ctrl+C` is pressed
- **THEN** the query is cancelled exactly as with `Esc`, and the TUI does not quit

#### Scenario: Cancel with nothing running
- **WHEN** `Esc` is pressed while no query runs and no completion menu is open
- **THEN** nothing changes and the shown result stays

#### Scenario: Esc closes the completion menu
- **WHEN** the completion menu is open, no query runs, and `Esc` is pressed
- **THEN** the menu closes, the editor text is unchanged, and the shown result stays

### Requirement: Query history
Every statement the TUI executes SHALL be appended to a history unless it equals the latest entry. `Alt+P`/`Alt+N` SHALL replace the editor buffer with the previous or next entry from any line; `Up`/`Ctrl+P` on the first line and `Down`/`Ctrl+N` on the last line SHALL do the same. Moving past the latest entry SHALL restore the unsaved buffer. The history SHALL persist in `$XDG_STATE_HOME/ladybug4j/tui-history` (default `~/.local/state/ladybug4j/tui-history`), keep at most the latest 1,000 entries, and a failure to read or write it SHALL be logged and SHALL NOT stop the TUI.

#### Scenario: Recall the previous statement
- **WHEN** `RETURN 1` and then `RETURN 2` are run and the previous-history key is pressed twice
- **THEN** the editor holds `RETURN 1`

#### Scenario: History survives a restart
- **WHEN** a statement is run, the TUI is quit, and the TUI is started again with the same state directory
- **THEN** the previous-history key recalls that statement

#### Scenario: Unwritable history
- **WHEN** the history file cannot be written
- **THEN** the query runs and is shown as usual, and the failure is recorded in the package log

#### Scenario: Up moves within a multi-line buffer first
- **WHEN** the editor holds three lines with the cursor on line 3, `RETURN 1` was run before, and `Ctrl+P` is pressed three times
- **THEN** the first two presses move the cursor to lines 2 and 1 without changing the text, and the third replaces the buffer with `RETURN 1`

#### Scenario: The unsaved buffer comes back
- **WHEN** the editor holds the unsaved text `MATCH (n)`, `Alt+P` recalls an entry, and `Alt+N` is pressed
- **THEN** the editor holds `MATCH (n)` again

## ADDED Requirements

### Requirement: Completion while typing
While the user types in the editor, the TUI SHALL request completions for the statement at the cursor from `Database.completions` once typing pauses, off the interface thread, and SHALL show the candidates in a menu at the cursor with each candidate's kind. A completion key SHALL request them at once. When there are no candidates the menu SHALL stay closed.

#### Scenario: Label candidates
- **WHEN** `MATCH (n:Per` is typed on the committed benchmark fixture database and typing pauses
- **THEN** a completion menu opens at the cursor and lists `Person` as a label

#### Scenario: Statement in a multi-statement buffer
- **WHEN** the buffer holds `RETURN 1;` on line 1, and `MATCH (n) RET` is typed on line 2
- **THEN** the menu lists the keyword `RETURN`

#### Scenario: No candidates
- **WHEN** the word at the cursor matches no candidate
- **THEN** no menu is shown and the editor keeps focus

### Requirement: Stale completions are dropped
A completion request SHALL be issued only after typing has paused, and its candidates SHALL be shown only if the editor text and cursor are still those the request was made for. A newer request SHALL supersede an older one, whose candidates SHALL never be shown.

#### Scenario: Fast typing
- **WHEN** several characters are typed faster than the pause
- **THEN** at most one completion request is issued, for the text after the last character

#### Scenario: Text changed during a request
- **WHEN** the editor text changes after a request was issued and before its candidates arrive
- **THEN** those candidates are not shown

### Requirement: Completion insertion
In the open completion menu, `Up` and `Down` SHALL move the selection, and `Tab` or `Enter` SHALL replace the partial word, from the candidate's replace start up to the cursor, with the selected candidate, put the cursor after it, and close the menu. Text outside the replaced word SHALL be unchanged.

#### Scenario: Insert a label
- **WHEN** the menu for `MATCH (n:Per` lists `Person` and `Tab` is pressed with it selected
- **THEN** the editor holds `MATCH (n:Person` with the cursor at its end

#### Scenario: Insert in the middle of a buffer
- **WHEN** line 1 holds `MATCH (n) RET` with the cursor after `RET`, line 2 holds `RETURN 2;`, and the keyword `RETURN` is inserted
- **THEN** line 1 holds `MATCH (n) RETURN` and line 2 is unchanged

#### Scenario: Select another candidate
- **WHEN** the menu lists several candidates and `Down` and then `Enter` are pressed
- **THEN** the second candidate is inserted, and no line break is added

### Requirement: Schema browser
A schema key SHALL show or hide a schema browser built from `Database.catalog()`, read once off the interface thread. It SHALL list node tables and relationship tables as separate groups, each table with its properties, and each property with its type, a primary-key mark, an unsupported-type mark when its support level is not supported, and its index mode (`NATIVE`, `REBUILT`, or `SCAN`) when it has an index. Selecting a table or property SHALL insert its name at the editor cursor.

#### Scenario: Navigate to a property
- **WHEN** the schema browser is opened on the committed benchmark fixture database and the user moves to the node table `Person` and expands it
- **THEN** its properties are listed with their types, and its primary-key property shows the primary-key mark and the index mode that `Database.catalog()` reports

#### Scenario: Relationship tables
- **WHEN** the schema browser is opened on the committed benchmark fixture database
- **THEN** every relationship table of the fixture is listed in the relationship group and none in the node group

#### Scenario: Insert a name
- **WHEN** the property `firstName` of `Person` is selected in the schema browser
- **THEN** `firstName` is inserted at the editor cursor and the editor has focus

#### Scenario: Hide and show
- **WHEN** the schema key is pressed twice
- **THEN** the browser is shown and then hidden, and the editor has focus again

### Requirement: Explain pane
An explain key SHALL show the physical plan, and a codegen key the code generation report, of the statement the run key would run, using `Connection.explain`, off the interface thread, in the Explain tab, which becomes active. The pane SHALL name which of the two it shows. A failure SHALL be shown in the pane as `<code>: <message>`. Explaining SHALL NOT change the shown result or the query state.

#### Scenario: Physical plan
- **WHEN** a supported statement is in the editor and the explain key is pressed
- **THEN** the Explain tab is active and shows, line by line, the text `Connection.explain` returns for that statement

#### Scenario: Code generation report
- **WHEN** a supported statement is in the editor and the codegen key is pressed
- **THEN** the Explain tab shows the text `Connection.explain(statement, codegen=True)` returns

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

#### Scenario: Cut query
- **WHEN** a query is cut at the row cap
- **THEN** the Profile tab says there is no profile because the result was not read to its end

#### Scenario: Failed query
- **WHEN** a statement fails
- **THEN** the Profile tab no longer shows the previous query's profile and says that the last query failed

### Requirement: Memory pane
The Memory tab SHALL show, from `Database.memory_status()`, the budget, the per-query limit, and the reserved bytes, each memory pool's current, high-water, and share bytes, and every holder of the `CLIENT_RESULTS` pool with its bytes. It SHALL refresh whenever the status bar's memory summary refreshes and when the tab is opened.

#### Scenario: Pools and holders
- **WHEN** a multi-batch query finished with its rows shown and the Memory tab is opened
- **THEN** it shows a row for every pool of the memory-status table with current and high-water bytes, and lists the shown result's `CLIENT_RESULTS` holder with its bytes

### Requirement: Close the shown result
A close-result key SHALL drop every batch of the shown result while no query runs, so the result's `CLIENT_RESULTS` bytes return, clear the results grid, and refresh the memory summary and the Memory tab. While a query runs, the key SHALL do nothing but say in the status bar that a query is running.

#### Scenario: Release the pinned result
- **WHEN** a multi-batch query finished with its rows shown and the close-result key is pressed
- **THEN** the grid is empty, and the next memory refresh lists no `CLIENT_RESULTS` holder of that query and shows current `CLIENT_RESULTS` bytes at their value before the query

#### Scenario: Close while running
- **WHEN** a query runs and the close-result key is pressed
- **THEN** the query keeps running, and the status bar says a query is running

### Requirement: Side tables hold no result memory
The catalog, completion, explain, profile, and memory-status tables the TUI reads SHALL be converted to the values it displays on the worker that read them and released there, so that the only `CLIENT_RESULTS` holder the TUI keeps is the shown result.

#### Scenario: After browsing
- **WHEN** the schema browser, a completion menu, the Explain tab, the Profile tab, and the Memory tab have each been shown, and the shown result is closed
- **THEN** the memory-status table lists no `CLIENT_RESULTS` holder

### Requirement: Focus moves between regions
The focusable regions SHALL be the editor, the schema browser when shown, and the content of the active tab. `F6` SHALL move focus to the next region and `Shift+F6` to the previous one, in that order, from every region, without changing the editor text.

#### Scenario: Cycle through regions
- **WHEN** the schema browser is shown, the editor has focus, and `F6` is pressed three times
- **THEN** focus moves to the active tab's content, then the schema browser, then back to the editor, and the editor text is unchanged

#### Scenario: Hidden schema browser is skipped
- **WHEN** the schema browser is hidden and `F6` is pressed twice from the editor
- **THEN** focus moves to the active tab's content and back to the editor

### Requirement: Context help line
The help line SHALL show the most common keys of the region that has focus, or of the completion menu while it is open, as `<description>: <key>` entries in a fixed order. It SHALL always end with the entry that opens the key map. When the entries do not fit the width, the help line SHALL drop entries from the end of the region's list and keep the key-map entry.

#### Scenario: Follows focus
- **WHEN** focus moves from the editor to the schema browser
- **THEN** the help line changes from the editor's keys, which include run and cancel, to the schema browser's keys, which include expand and insert

#### Scenario: Completion menu open
- **WHEN** the completion menu opens in the editor
- **THEN** the help line shows the menu's keys to move, insert, and close, and returns to the editor's keys when the menu closes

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

### Requirement: Emacs-style movement in the editor
The editor SHALL accept the terminal's emacs-style movement keys as alternatives: `Ctrl+F`/`Ctrl+B` move right/left, `Alt+F`/`Alt+B` one word right/left, `Ctrl+P`/`Ctrl+N` up/down, `Ctrl+A`/`Ctrl+E` to line start/end, and `Alt+<`/`Alt+>` to buffer start/end. Each SHALL behave exactly like its arrow, `Home`/`End`, or `Ctrl+Home`/`Ctrl+End` counterpart.

#### Scenario: Character and word movement
- **WHEN** the editor holds `MATCH (person)` with the cursor at the start and `Alt+F`, `Ctrl+F`, `Ctrl+F` are pressed
- **THEN** the cursor is where `Ctrl+Right`, `Right`, `Right` would put it

#### Scenario: Line and buffer ends
- **WHEN** the cursor is inside line 2 of a three-line buffer and `Ctrl+E`, then `Alt+>`, then `Alt+<` are pressed
- **THEN** the cursor is at the end of line 2, then at the end of the buffer, then at its start

### Requirement: Emacs-style editing in the editor
The editor SHALL accept emacs-style editing keys: `Ctrl+D`/`Ctrl+H` delete the character right/left of the cursor, `Ctrl+K` kills to the line end, `Ctrl+U` to the line start, `Ctrl+W` and `Alt+Backspace` the word left, `Alt+D` the word right, `Ctrl+Y` inserts the last killed text, `Ctrl+T` swaps the two characters at the cursor, `Ctrl+_` undoes, and `Ctrl+G` acts as `Esc`. Consecutive kills SHALL join into one killed text.

#### Scenario: Kill and yank
- **WHEN** the editor holds `RETURN 1 AS x` with the cursor after `RETURN 1`, `Ctrl+K` is pressed, the cursor is moved to the start, and `Ctrl+Y` is pressed
- **THEN** the editor holds ` AS xRETURN 1`

#### Scenario: Consecutive kills join
- **WHEN** `Ctrl+W` is pressed twice at the end of `RETURN a b` and then `Ctrl+Y` is pressed
- **THEN** the editor holds `RETURN a b` again

#### Scenario: Transpose
- **WHEN** the editor holds `RETRUN` with the cursor between `R` and `U` and `Ctrl+T` is pressed
- **THEN** the editor holds `RETURN`

#### Scenario: Ctrl+G closes the completion menu
- **WHEN** the completion menu is open and `Ctrl+G` is pressed
- **THEN** the menu closes exactly as with `Esc`

### Requirement: Emacs-style navigation outside the editor
The completion menu, results grid, schema browser, Explain, Profile, and Memory panes, and the key map SHALL accept `Ctrl+N`/`Ctrl+P` as `Down`/`Up` and `Alt+<`/`Alt+>` as top/bottom. The results grid and the panes SHALL also accept `Ctrl+F`/`Ctrl+B` as `Right`/`Left` and `Ctrl+V`/`Alt+V` as page down/up. The key map and help line SHALL list each alternative next to its main key.

#### Scenario: Completion menu
- **WHEN** the completion menu lists several candidates and `Ctrl+N` then `Tab` is pressed
- **THEN** the second candidate is inserted

#### Scenario: Results grid
- **WHEN** the results grid of a 10,000-row result has focus and `Ctrl+V`, then `Alt+>`, then `Alt+<` is pressed
- **THEN** the grid scrolls one page down, then to the last row, then to the first row

#### Scenario: Listed together
- **WHEN** the key map is opened from the results grid
- **THEN** the line for moving down names both `down` and `ctrl+n`
