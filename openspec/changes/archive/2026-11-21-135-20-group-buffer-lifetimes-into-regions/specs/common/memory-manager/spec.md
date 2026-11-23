## MODIFIED Requirements

### Requirement: Client results hold the CLIENT_RESULTS pool
Each execution SHALL create a `CLIENT_RESULTS` holder named `result <executionId>` before its root pipeline starts, limited by the per-query limit, whose governor is in the result-stream region mode. The root collector's result batches SHALL be slices of that region from the moment a batch is started, reserved at the granularity of the region's chunks, never evicted. The holder SHALL close when the stream has ended or closed and every batch taken from it was released; untaken batches SHALL be released when the stream fails or closes.

#### Scenario: Result survives query cleanup in its own pool
- **WHEN** a query's production ends and its query scope and governor have closed while the consumer still holds taken batches
- **THEN** the taken batches are readable, `EXECUTION` current bytes have returned to their value before the query, the query holder is gone, and `CLIENT_RESULTS` holds the result region's chunk bytes, at least the batches' bytes, under `result <executionId>`

#### Scenario: Move does not change the total
- **WHEN** a streaming query's root collector starts, fills, and publishes result batches
- **THEN** each batch's bytes are reserved once, within the result region's chunks, under `result <executionId>` and never under the query's `EXECUTION` holder

#### Scenario: Failed query has no client result bytes
- **WHEN** a query fails or is cancelled after its collector started result batches and before the consumer took any
- **THEN** its `result` holder closes and `CLIENT_RESULTS` current bytes return to their value before the query

#### Scenario: Close returns the result's bytes
- **WHEN** the stream is closed and every batch taken from it is closed
- **THEN** `CLIENT_RESULTS` current bytes drop by the result region's chunk bytes and its holder no longer appears in the memory status
