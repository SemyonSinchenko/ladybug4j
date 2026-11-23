## MODIFIED Requirements

### Requirement: Exported results stay accounted until release
The bytes of every batch handed out by an exported stream SHALL stay in `CLIENT_RESULTS` under the result's holder at least until that batch's array is released; the release SHALL mark the batch's slices of the result-stream region closed, and their bytes SHALL return when their region epoch closes. Bytes allocated for the export itself, such as packed Boolean bitmaps, SHALL be slices of the same region with the same lifetime. The holder SHALL close when the stream and every array obtained from it are released, whichever is last.

#### Scenario: Bytes held while arrays are live
- **WHEN** a result is exported, the consumer imports one batch, releases the stream, and keeps the batch
- **THEN** the result's holder still holds that batch's bytes in `CLIENT_RESULTS`, and the batch stays readable

#### Scenario: Last release returns the bytes
- **WHEN** the consumer then releases the kept batch
- **THEN** the result's holder disappears from the memory status and `CLIENT_RESULTS` current bytes return to their value before the query

#### Scenario: Release marks the slices closed
- **WHEN** an exported batch whose arrays and export buffers are slices of the result's region is released while the result's holder stays open
- **THEN** the region has no open slice left for that batch, and its bytes return to zero only once the holder's last token is released

### Requirement: Release exactly once, in any order
Each release callback SHALL release its structure exactly once and mark it released as the C Data Interface requires. The stream and its arrays SHALL be releasable in any order, and each byte of the result SHALL be returned exactly once: the bytes of an epoch retired at the retention cap when its last array is released, every other byte when the last of the stream and its arrays is released.

#### Scenario: Arrays released after the stream
- **WHEN** a consumer reads all batches, releases the stream first, and then the batches in reverse order
- **THEN** every release succeeds, the bytes are returned once after the last release, and no leak or double release is reported

#### Scenario: Released struct is marked
- **WHEN** an exported array is released
- **THEN** its `release` member is null afterwards, and the bytes it covered are returned at most once

### Requirement: Release is thread-safe and non-blocking
Release callbacks SHALL be callable from any thread, including a native thread that was never attached to the JVM, and concurrently with each other. They MUST NOT wait on a lock held across query execution or I/O, MUST NOT wait for any timeout, and MUST NOT call back into the consumer. A release that drops the last authority of a result-stream region epoch SHALL close that epoch's segment scope and return its bytes on the releasing thread.

#### Scenario: Release from an unattached native thread
- **WHEN** an exported array's release callback is invoked on a native thread created outside the JVM
- **THEN** the release completes, the bytes are returned once the export is fully released, and the thread is not left attached to the JVM

#### Scenario: Concurrent releases
- **WHEN** the batches of one export are released concurrently from several threads, many times with a fixed seed
- **THEN** every run returns the result's bytes exactly once and reports no leak

### Requirement: The stream pulls from the running query
Exporting a result SHALL hand the consumer a stream over the running query: each `get_next` SHALL take the next result batch from the query's hand-off, waiting as specified for streamed results, and SHALL export exactly that batch as one Arrow array. The end of the query's stream SHALL be the end of the Arrow stream.

#### Scenario: One array per result batch
- **WHEN** a result of several result batches is exported and read to its end
- **THEN** the consumer receives one array per result batch, with the same row counts, and then end of stream

#### Scenario: Backpressure through get_next
- **WHEN** an exported query's result is many times larger than the hand-off capacity and the consumer pauses after its first `get_next`
- **THEN** the query's workers park, and the result's bytes held in `CLIENT_RESULTS` stay within the bound of the processor pipeline-runtime scenario "Slow consumer bounds memory" until the consumer calls `get_next` again
