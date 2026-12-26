# Proposal

Depends on: 017-add-storage-provider-spi.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

The icebug-disk (328) and GraphAr (327) providers store tables as Parquet. The common Java readers
pull Hadoop, which conflicts with the small-jar goal (fat jar 12.7 MB against a 13 MiB budget,
7 % headroom, 2026-12-10). Several earlier decisions were taken without any producer of encoded
data and should be revisited once Parquet delivers it:

- String layout was fixed as offsets plus data (change 133). That was analysis only, with no
  prototype, on LDBC SF0.1 at one worker; low-cardinality columns repeated 764-22,617x there.
- Change 160 removed encoding facts and the ASCII string kernels because "no producer ever declared
  ASCII"; `DictionaryStringFilter` is called by no query path and was left undecided.
- "No encoded-domain execution" rested on string predicates being 0-1.9 % of LDBC (changes 135, 160).
- `main/arrow-export` already requires dictionary export, which is never emitted.
- Spill compression was set aside because zstd-jni is native (137); a pure-Java codec was never
  measured. Parquet needs pure-Java codecs anyway.

### Library options evaluated (2026-12-11)

- **Hardwood** (`github.com/hardwood-hq/hardwood`, Apache-2.0, JDK 21+, no Hadoop, very active; 1.0.0
  2026-06, writer since 1.1.0.CR1 2026-11). Near-complete format coverage (all encodings, nested types,
  geospatial/VARIANT/UUID, statistics, page index, Bloom filters, S3 without the AWS SDK, input hardening
  and fuzzing). Does not fit the engine's memory model: it decodes into fresh heap arrays per batch
  (validity `long[]`, offsets `int[]`, data `byte[]`), never reused; upstream issue #737 declined caller-
  supplied buffers and a reuse mode; a smoke probe (one 100k-row, 7-column file, laptop) allocated
  99-136 B of heap per row. No Arrow output in core; an optional `hardwood-arrow` module is an open PR
  (#1526, Arrow 20) that copies from those heap arrays. Snappy/ZSTD/LZ4/Brotli need optional native
  (JNI) libraries; only GZIP is pure Java. Core jar 1.72 MB (1.1.0.CR1). No `module-info`.
- **parquet-java** needs Hadoop classes and produces per-value objects; **arrow-dataset** is C++ over JNI.
- **Metadata from Hardwood, physical reader ours** (maintainer direction 2026-12-11). Hardwood's footer layer is
  self-contained: public `ParsedFooter.readFrom(InputFile)` (implementation imports only `InputFile` and the
  metadata records) and public records `FileMetaData`, `RowGroup`, `ColumnChunk`, `ColumnMetaData`,
  `Statistics`, `ColumnIndex`, `OffsetIndex`, `PageLocation`, `SchemaElement`, `LogicalType`, `Encoding`
  (~1.5k lines); the Thrift readers (~5.6k lines) import only those records, the compact reader, a `Lazy`
  utility and `ParquetReadException`, never decoders or codecs. `InputFile` is a four-method interface
  (`open`, `readRange(offset, length)` -> `ByteBuffer`, `length`, `name`) that the provider implements over its
  own accounted I/O. Page-header, column-index and offset-index readers are in `dev.hardwood.internal.thrift`
  (no `module-info`; reachable but unstable). Plan: vendor the metadata and Thrift subset (~7.5k lines,
  Apache-2.0, provenance and sync note like `re2j/`), propose upstream a small metadata artifact with public
  page-header and index readers, and switch to that dependency if it appears. The engine's own code starts at
  page bytes: decompression, decoding, Arrow buffers. Depending on all of `hardwood-core` (1.72 MB, codecs are
  optional Maven deps) exceeds the jar budget's ~0.95 MB headroom.
- Decision for the physical reader, unless the design finds otherwise: an own physical reader that decodes
  straight into memory-manager Arrow buffers (flat columns first: PLAIN, dictionary, RLE/bit-packed,
  DELTA_*, BYTE_STREAM_SPLIT; V1/V2 pages; statistics and page index as zone maps; uncompressed,
  pure-Java Snappy, JDK GZIP; ZSTD against the jar budget), porting algorithms, hardening rules and test
  strategy from Hardwood with Apache-2.0 attribution. Hardwood itself is welcome outside the core jar: as
  a test oracle and fixture writer, and later as the writer of an optional export subproject. Re-evaluate
  a dependency if Hardwood ships caller-buffer/off-heap output and an accepted Arrow module (watch issues
  #153, #737, #1526, #1859). Estimated size of an own reader: 6-10k lines flat, roughly double with
  nested types.

## What Changes

- A small pure-Java Parquet reader with no Hadoop dependency, decoding pages straight into the
  engine's Arrow-compatible layout under the memory manager.
- Dictionary pages kept as dictionary vectors where the consumer can use them; strings in a form
  that fits `Utf8View` or offsets plus data, decided by the design with a measurement.
- Row-group statistics and page-index pruning exposed as provider zone maps.
- Local files first, through the page cache; the codec set (uncompressed, Snappy, others) decided
  by the design against the jar budget.
- Fixtures written by a pinned reference writer, with a manifest, and a reference decoder check as
  for native fixtures (changes 07, 09, 10).

## Non-goals

- Writing Parquet; remote object storage and async reads (030).
- A provider: this change is the reader that 328 and 327 use.

## Capabilities

### New Capabilities
- To be decided in the design: a `format/parquet` capability, or requirements inside
  `storage/provider-contract`.

### Modified Capabilities
- `common/vector-layout`: dictionary and view string forms, if adopted.
- `storage/page-cache`: Parquet pages through the shared cache.
- `testing/storage-fixtures`: Parquet fixtures and manifests.
- `project/build`: jar budget for the reader and codecs.

## Impact

`storage` (or a new reader module), `common` (vector forms), `tools` (fixture generator),
`fixtures`, `runtime-dependencies.json`.
