# Spec Delta

## ADDED Requirements

### Requirement: Embedded initialization
The session facade SHALL offer one static initialization call for an embedding launcher, taking a log directory and a log level. It SHALL run the engine's startup validation, route engine logging to the log directory, route Java's standard output and standard error to that directory, and return the build version. Repeating it with equal arguments SHALL do nothing; different arguments SHALL fail with the invalid-state client error.

#### Scenario: Initialization configures logging
- **WHEN** an embedding JVM calls the initialization with a writable directory and level `INFO`
- **THEN** it returns the build version, an engine log file exists in that directory, and a record logged at `INFO` by engine code is written to it

#### Scenario: Standard streams are redirected
- **WHEN** engine or library code writes to `System.out` or `System.err` after initialization
- **THEN** the text is written to a file in the log directory and not to the process's standard streams

#### Scenario: Validation failure
- **WHEN** the initialization runs in a JVM that lacks a required JVM option
- **THEN** it fails with a client error whose code is the startup diagnostic and whose message names every missing option, and logging is unchanged

#### Scenario: Repeated initialization
- **WHEN** the initialization is called a second time with a different level or directory
- **THEN** it fails with the invalid-state client error and the first configuration stays in effect

#### Scenario: Unusable log directory
- **WHEN** the log directory cannot be created or written
- **THEN** the initialization fails with the invalid-argument client error naming the directory

### Requirement: Log levels for embedding
The initialization SHALL accept exactly the levels `DEBUG`, `INFO`, `WARNING`, `ERROR`, and `OFF`, and apply each to every engine logger and to the logging of bundled libraries. Any other level SHALL fail with the invalid-argument client error.

#### Scenario: Library logging follows the level
- **WHEN** the initialization is called with level `WARNING` and a bundled library logs a warning through its logging API
- **THEN** the warning appears in the engine log file, and nothing is written to standard error

#### Scenario: Unknown level
- **WHEN** the initialization is called with level `TRACE`
- **THEN** it fails with the invalid-argument client error

### Requirement: Internal failures are logged
When a session method maps an unexpected throwable to the internal client error, it SHALL log that throwable with its stack trace and causes at error level before throwing, and the client error's message SHALL stay free of stack traces.

#### Scenario: Internal failure stack trace
- **WHEN** a session method fails with an unexpected runtime exception after embedded initialization
- **THEN** the caller receives the internal client error without a stack trace in its message, and the engine log contains the exception's type, message, and stack trace
