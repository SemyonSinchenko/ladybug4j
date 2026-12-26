# Proposal

Draft stub (2026-12-24, maintainer request); the maintainer places it in the order table.

Depends on: 201-add-byte-source-spi-for-remote-storage.

## Why

Graph datasets in GraphAr, Parquet and icebug-disk form commonly live in S3 or S3-compatible stores (MinIO, R2,
GCS's interoperability mode). This draft is the first remote byte source, shipped as a plugin so that the core keeps
its dependency footprint.

## What Changes

- A separate Gradle subproject and plugin module implementing the byte-source SPI for `s3://`. It provides ranged
  GETs, request concurrency limits, retries with finite timeouts, and an etag or version-id snapshot identity.
- Client choice for the design: the AWS SDK v2 (large, complete) or a small signed-HTTP client over the JDK
  `HttpClient` (SigV4 only). Jar size and the dependency allowlist are part of the decision.
- Credentials come only from the plugin's configuration and the standard provider chain. Nothing goes into the core.
- Tests use a local S3-compatible server where possible. A smoke run reads a GraphAr fixture through S3. AWS
  measurement of read-ahead settings comes later, against local disk on the same host.

## Non-goals

- Writes, multipart upload, bucket management.

## Impact

New plugin subproject. `runtime-dependencies.json` of the plugin distribution only.
