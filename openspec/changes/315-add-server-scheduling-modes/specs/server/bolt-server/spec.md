## MODIFIED Requirements

### Requirement: Server operations endpoints
The server SHALL expose, on its HTTP port, a health endpoint with liveness and readiness groups and a `ladybug4j` component that is up while the Bolt listener runs and reports the Bolt port, the open connections and the query admission counters, and metrics for open, accepted and refused Bolt connections and for running, queued, admitted, rejected and timed-out queries.

#### Scenario: Health and metrics
- **WHEN** a client reads the health endpoint and the accepted-connections metric of a running server
- **THEN** both answer, and the health names the `ladybug4j` component with the Bolt port

## ADDED Requirements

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
