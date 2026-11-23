## MODIFIED Requirements

### Requirement: Results are released when replaced
When a new query starts, the TUI SHALL close the previous result if it is still open and drop every batch it read, so the previous query's `CLIENT_RESULTS` bytes return. Quitting SHALL close the shown result, the TUI's connection, and the database the TUI opened.

#### Scenario: Repeated queries do not accumulate
- **WHEN** ten supported multi-batch queries are run one after another
- **THEN** after every run, the `CLIENT_RESULTS` holders belong to at most the latest query, and current `CLIENT_RESULTS` bytes do not exceed those of the same query read to its end

#### Scenario: Quit releases everything
- **WHEN** the TUI is quit with a result shown
- **THEN** the result, the connection, and the database are closed, and the process's live-export count returns to its value before the TUI started
