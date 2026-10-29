# arrow-export Specification

## Purpose

The Arrow C Data Interface export contract (compatibility level A0): how in-process clients receive query results and session tables as Arrow streams, which buffers cross zero-copy, which are copied, and how ownership returns to Ladybug4j through release callbacks.

## Requirements

### Requirement: Stream export fills a consumer-allocated stream
Exporting SHALL fill an `ArrowArrayStream` base struct that the consumer allocated and passed by address. Every schema, array, child struct, buffer, string, and private-data block the stream hands out SHALL be allocated and owned by Ladybug4j and freed only from its release callback. Ladybug4j MUST NOT keep the stream address, or any other consumer address, after the export call returns.

#### Scenario: Consumer owns only the base struct
- **WHEN** a result is exported into a stream struct allocated by the consumer, and the consumer then reads every batch and releases every array and the stream
- **THEN** every structure the stream handed out was allocated by Ladybug4j, all of them are freed by their release callbacks, and the export's allocator reports zero bytes afterwards

#### Scenario: Zero address
- **WHEN** an export is requested with stream address zero
- **THEN** the call fails with the invalid-argument client error and nothing is allocated

### Requirement: Logical type mapping
Each exported column SHALL use one fixed Arrow type per logical type: `INT64` as `int64`, `INT32` as `int32`, `DATE` as `date32` (days), `BOOL` as `bool`, `STRING` as `large_utf8`, and `INTERNAL_ID` as a non-nullable-children `struct<offset: int64, table: int64>`. Column names SHALL be the result's column names, in result order. A column of any other logical type SHALL fail the export with a stable unsupported-feature diagnostic before anything is handed out.

#### Scenario: Schema of a mixed result
- **WHEN** a result with columns of types `INT64`, `INT32`, `DATE`, `BOOL`, `STRING`, and `INTERNAL_ID` is exported
- **THEN** the stream's schema has format strings `l`, `i`, `tdD`, `b`, `U`, and `+s` with children `offset` (`l`) and `table` (`l`), in that order and with the result's column names

#### Scenario: Strings diverge from native only in offset width
- **WHEN** a `STRING` column is exported and imported by an Arrow consumer
- **THEN** its type is `large_utf8`, not native `v0.21.1`'s `utf8`, and every value equals the value native would return for the same row

#### Scenario: Unsupported column type
- **WHEN** a result contains a column whose logical type has no export mapping
- **THEN** the export fails with the stable Arrow-export unsupported diagnostic naming the type, and the stream struct is left untouched

### Requirement: Values round-trip exactly
Every exported value SHALL equal the value the Java result accessors return for the same row and column, including nulls, in the result's row order. Batches SHALL concatenate to the result's rows in order.

#### Scenario: Round trip through an Arrow importer
- **WHEN** a result is exported and imported with an Arrow C Data importer
- **THEN** the concatenated batches have the result's row count, and every cell equals the result's typed accessor value, with nulls in the same positions

#### Scenario: Empty result
- **WHEN** a result with zero rows is exported
- **THEN** the stream yields its schema and then end of stream, without any batch with rows

#### Scenario: All-null column
- **WHEN** a column whose every value is null is exported
- **THEN** every imported value of that column is null and the column's null count equals the batch length

### Requirement: Zero-copy and counted copies
Fixed-width value buffers, string offsets and string bytes, internal-ID children, and validity bitmaps SHALL be exported zero-copy as views of the result's own buffers. Packing one-byte `BOOL` values into Arrow bits SHALL be the only copy of query-result data at export, counted once per exported result as an interop copy. Only result buffers and buffers the export itself allocates SHALL be exported, never mapped pages or spill files.

#### Scenario: Zero-copy buffers
- **WHEN** a result with `INT64`, `STRING`, and `INTERNAL_ID` columns is exported
- **THEN** the exported buffers address the result's own buffers, and neither the interop copy counter nor the memory status's export copy bytes change

#### Scenario: Boolean copy is counted
- **WHEN** a result with one `BOOL` column of `n` rows is exported
- **THEN** the interop copy counter grows by the packed bitmap bytes for those rows, once, regardless of how many batches the consumer reads

#### Scenario: No pages are exported
- **WHEN** any result is exported
- **THEN** every exported buffer lies inside a buffer of the result or of the export itself, so none lies inside a page-cache frame or a mapped file region

### Requirement: Export copies are reported
The copies of an export SHALL be added to the database memory status's export copy bytes once, when the stream is handed to the consumer. An export that fails before then SHALL report no copy.

#### Scenario: Boolean copy in the memory status
- **WHEN** a result with one `BOOL` column of `n` rows is exported
- **THEN** the memory status's export interop copy bytes and export copied bytes each grow by the packed bitmap bytes for those rows

#### Scenario: An export that fails reports no copy
- **WHEN** an export fails before the consumer receives the stream
- **THEN** the memory status's export copy bytes are unchanged

### Requirement: Factorized and dictionary data
Factorized rows SHALL be flattened only by the result collector, as a counted result copy, and export SHALL add no further flattening. A dictionary-encoded string column SHALL be exported as an Arrow dictionary array only when the dictionary's lifetime is covered by the exported result's leases; otherwise its strings SHALL be materialized and the copy counted.

#### Scenario: Flattening is not repeated at export
- **WHEN** a query whose plan produces factorized tuples is run and exported
- **THEN** the result-copy counter grew during execution, and the export adds no copy to the memory status's export copy bytes

### Requirement: Validity tails are zero
Every exported validity bitmap SHALL have its bits beyond the batch length, up to the end of the bitmap's last byte, set to zero.

#### Scenario: Tail bits of a short last batch
- **WHEN** a nullable column of 70 rows is exported
- **THEN** the last batch's validity bitmap has bits 70 to the end of its last byte equal to zero

### Requirement: Exported results stay accounted until release
The bytes of an exported result SHALL stay in `CLIENT_RESULTS` under the result's holder until the stream and every array obtained from it are released, whichever is last. Bytes allocated for the export itself, such as packed Boolean bitmaps, SHALL be held in `CLIENT_RESULTS` for the same lifetime.

#### Scenario: Bytes held while arrays are live
- **WHEN** a result is exported, the consumer imports one batch, releases the stream, and keeps the batch
- **THEN** the result's holder still holds its bytes in `CLIENT_RESULTS`, and the batch stays readable

#### Scenario: Last release returns the bytes
- **WHEN** the consumer then releases the kept batch
- **THEN** the result's holder disappears from the memory status and `CLIENT_RESULTS` current bytes drop by the result's bytes plus the export's own bytes

### Requirement: Release exactly once, in any order
Each release callback SHALL release its structure exactly once and mark it released as the C Data Interface requires. The stream and its arrays SHALL be releasable in any order, and the result's bytes SHALL be returned exactly once, when the last of them is released.

#### Scenario: Arrays released after the stream
- **WHEN** a consumer reads all batches, releases the stream first, and then the batches in reverse order
- **THEN** every release succeeds, the bytes are returned once after the last release, and no leak or double release is reported

#### Scenario: Released struct is marked
- **WHEN** an exported array is released
- **THEN** its `release` member is null afterwards, and the bytes it covered are returned at most once

### Requirement: Release is thread-safe and non-blocking
Release callbacks SHALL be callable from any thread, including a native thread that was never attached to the JVM, and concurrently with each other. They MUST NOT wait on a lock held across query execution or I/O, MUST NOT wait for any timeout, and MUST NOT call back into the consumer.

#### Scenario: Release from an unattached native thread
- **WHEN** an exported array's release callback is invoked on a native thread created outside the JVM
- **THEN** the release completes, the bytes are returned once the export is fully released, and the thread is not left attached to the JVM

#### Scenario: Concurrent releases
- **WHEN** the batches of one export are released concurrently from several threads, many times with a fixed seed
- **THEN** every run returns the result's bytes exactly once and reports no leak

### Requirement: Exported results outlive their database
Closing the database while exports are live SHALL complete every other close step, SHALL leave the exported buffers readable, and SHALL NOT report the exported results as leaks. Releasing them after the database closed SHALL return their bytes.

#### Scenario: Release after database close
- **WHEN** a result is exported, the database is closed, and the consumer then reads the imported batch and releases it
- **THEN** the database close succeeds without a leak report, the values read are correct, and the release returns the result's bytes to zero

### Requirement: Batch production allocates bounded memory
Producing each exported batch SHALL allocate no native memory and a bounded number of Java objects that depends on the column count and not on the batch's row count.

#### Scenario: Allocation per batch
- **WHEN** batches of 1,024 and of 65,536 rows of the same columns are produced
- **THEN** the per-thread allocated heap bytes per batch, measured with `ThreadMXBean`, are equal within a documented constant and under the documented per-column budget

### Requirement: A0 is claimed in the support matrix
The support matrix SHALL claim compatibility level A0 for exactly the exported logical types, with the zero-copy and copy cases of each type stated.

#### Scenario: Matrix lists A0 types
- **WHEN** the support matrix is regenerated
- **THEN** it lists A0 for `INT64`, `INT32`, `DATE`, `BOOL`, `STRING`, and `INTERNAL_ID`, marks `BOOL` as copied and `STRING` as `large_utf8`, and lists no other type as exportable
