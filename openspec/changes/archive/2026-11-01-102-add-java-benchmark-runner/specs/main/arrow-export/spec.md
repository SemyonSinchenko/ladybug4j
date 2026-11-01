# Spec Delta

## ADDED Requirements

### Requirement: Java callers export a query result
A Java caller SHALL be able to export a `QueryResult` from executing a prepared statement into a consumer-allocated Arrow stream, with the same schema, values, copies, accounting and release rules as a client-session export. The stream SHALL take the result over. A result that was closed, already exported, or that already handed out a batch SHALL fail with an invalid-state error without touching the address.

#### Scenario: Re-executed statement exported each time
- **WHEN** one prepared statement is executed three times and each result is exported into its own stream, imported and read to the end
- **THEN** all three streams yield the same rows, the statement is prepared only once, and after every stream is released no export is live and no result bytes remain accounted

#### Scenario: Same behavior as the client session
- **WHEN** a query is exported once through a client-session handle and once through the Java export of an executed prepared statement
- **THEN** both streams have the same schema and values, and both record the same copied bytes per copy reason

#### Scenario: Result already read
- **WHEN** a caller takes one batch from a result and then exports it
- **THEN** the export fails with an invalid-state error, the address is untouched, and the result can still be read and closed by the caller

#### Scenario: Exported twice
- **WHEN** a caller exports a result a second time
- **THEN** the second export fails with an invalid-state error, the address is untouched, and the first stream is unaffected
