## MODIFIED Requirements

### Requirement: Bolt status codes
Engine failures SHALL map to Neo4j status codes by the client error's cause code first and its error code second: unsupported features to `Neo.ClientError.Statement.UnsupportedOperationError`; value overflow and runtime value errors to `Neo.ClientError.Statement.ArithmeticError`; value conversion errors and invalid arguments to `Neo.ClientError.Statement.ArgumentError`; parser errors to `Neo.ClientError.Statement.SyntaxError`; binder errors to `Neo.ClientError.Statement.SemanticError`; cancellation to `Neo.ClientError.Transaction.Terminated`; execution timeouts to `Neo.ClientError.Transaction.TransactionTimedOut`; the memory limit to `Neo.TransientError.General.TransactionMemoryLimit`; the admission timeout to `Neo.TransientError.Statement.ExecutionTimeout`; a full admission queue to `Neo.TransientError.Request.NoThreadsAvailable`; other execution failures to `Neo.DatabaseError.Statement.ExecutionFailed`; and anything else to `Neo.DatabaseError.General.UnknownError`.

#### Scenario: Client and database errors are told apart
- **WHEN** a statement names an unknown label, and another statement passes a map parameter
- **THEN** the first fails with `Neo.ClientError.Statement.SemanticError` and the second with `Neo.ClientError.Statement.UnsupportedOperationError`

#### Scenario: A full admission queue is a transient error
- **WHEN** a statement fails with `LBJ-processor-admission-rejected`
- **THEN** the session's `FAILURE` carries `Neo.TransientError.Request.NoThreadsAvailable`, which drivers treat as retryable
