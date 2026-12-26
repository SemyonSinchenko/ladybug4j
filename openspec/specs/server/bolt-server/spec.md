# bolt-server Specification

## Purpose

The server distribution: a Spring Boot application that serves one database to Bolt drivers over TCP or TLS, with authentication, connection limits, shutdown and operations endpoints.

## Requirements

### Requirement: Bolt server
The server SHALL open one configured database with the Bolt result format and accept Bolt connections on a configured host and port, by default `localhost:7687`, each served as one Bolt session on its own thread. With an SSL bundle named in its settings it SHALL accept only TLS connections. It SHALL authenticate Bolt basic tokens against configured users, compared in constant time, and SHALL refuse to start in that mode without users; a `none` mode SHALL accept every client. Every public database option SHALL be settable as a server setting by its key.

#### Scenario: The official driver queries the database
- **WHEN** the official Neo4j Java driver connects with a configured user and runs a parameterized query returning nodes, a 62,500-row result, a failing statement and a read transaction
- **THEN** it receives the nodes with their labels and properties, every row, a client error for the failing statement followed by a working session, and the transaction's result; wrong credentials fail with an authentication error

#### Scenario: TLS from an SSL bundle
- **WHEN** the server uses an SSL bundle and a driver connects with `bolt+ssc://`, and another with plain `bolt://`
- **THEN** the first queries the database and the second fails

### Requirement: Bolt connection limits and shutdown
The server SHALL keep at most its configured number of Bolt connections open and close any connection beyond it at once, counting it as refused. It SHALL close a connection that stays silent between messages for longer than its idle timeout, releasing any result the session holds. On shutdown it SHALL stop accepting, cancel every session's statement, close every connection, wait at most its shutdown timeout for the sessions to end, and only then close the database.

#### Scenario: A connection beyond the limit
- **WHEN** a server with a limit of four holds four open connections and a fifth connects
- **THEN** the fifth is closed without an answer and the refused count grows by one

#### Scenario: An idle connection
- **WHEN** a client completes the handshake and then stays silent for longer than the idle timeout
- **THEN** the server closes the connection

#### Scenario: Shutdown with a half-read result
- **WHEN** the listener stops while a client holds a result it has read one page of
- **THEN** the client's next fetch fails, no connection stays open, the port refuses connections and the database reports no running execution

### Requirement: Server operations endpoints
The server SHALL expose, on its HTTP port, a health endpoint with liveness and readiness groups and a `ladybug4j` component that is up while the Bolt listener runs and reports the Bolt port, the open connections and the query admission counters, and metrics for open, accepted and refused Bolt connections and for running, queued, admitted, rejected and timed-out queries.

#### Scenario: Health and metrics
- **WHEN** a client reads the health endpoint and the accepted-connections metric of a running server
- **THEN** both answer, and the health names the `ladybug4j` component with the Bolt port

### Requirement: Server admission settings
The server SHALL accept the database's admission settings, `max_running_queries`, `max_queued_queries` and `memory_wait_timeout_ms`, and its `threads`, as server settings, so that a server can bound the queries running at once, the queries waiting, and how long they wait, and shed load beyond that with a retryable Bolt error.

#### Scenario: One running, one waiting, one refused
- **WHEN** a server with one running slot and one queue place has a client holding a half-read large result, a second client's query waiting, and a third client runs a query
- **THEN** the third fails at once with `Neo.TransientError.Request.NoThreadsAvailable`, and the second's query returns its result after the first result is read to its end

### Requirement: Multi-client load command
The build SHALL provide one command that runs a query from many concurrent Bolt clients against a running server through the official Java driver, for a list of client counts, each after a warm-up period, and prints per client count the completed and failed queries, queries and rows per second, and the p50, p99 and maximum latency.

#### Scenario: A load run reports every client count
- **WHEN** the load command runs a query with client counts 1, 4 and 16 against a running server
- **THEN** it prints one line per client count with those measurements, and no client fails
