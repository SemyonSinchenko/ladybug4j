# Spec Delta

## MODIFIED Requirements

### Requirement: Errors are Python errors
Every failure the package raises SHALL be an instance of one package error base class carrying a stable code, a message, and a source span or none. No Java exception type, JPype exception type, or Java stack trace SHALL reach the caller. A failure without a client code SHALL get a package code, and its message SHALL name the per-process log directory.

#### Scenario: Syntax error with span
- **WHEN** a query with a syntax error is executed
- **THEN** the raised error is a package query error whose code is `LBJ-client-parser`, whose message is the native parser text, and whose span is the client error's code-point span

#### Scenario: Unsupported feature
- **WHEN** a query using an unsupported clause is executed
- **THEN** the raised error is a package unsupported-feature error whose code is that feature's stable diagnostic

#### Scenario: Error during streaming
- **WHEN** a result's stream fails after the first batch, for example because an evaluation error happened on a later row
- **THEN** reading the next batch raises a package error whose code is the stable diagnostic at the start of the stream's error text, and not a pyarrow error

#### Scenario: Unexpected Java failure
- **WHEN** a bridge call fails with a Java throwable that is not a client exception, including a JVM error
- **THEN** the raised error has code `LBJ-python-java-error`, its message names the Java type and the log directory, it has no Java cause or traceback attached, and the Java stack trace is written to the Python log of that directory
