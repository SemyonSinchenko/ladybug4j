# s3-byte-source Specification

## Purpose

The optional `s3` byte-source plugin: S3 and S3-compatible object stores as read-only database locations, through signed ranged requests with bounded retries and entity-tag snapshot pinning.

## Requirements

### Requirement: S3 byte source plugin
An optional `s3` module SHALL implement the byte-source interface for `s3://bucket/key` locations with no dependency beyond the JDK and the storage SPI. It SHALL take versions and existence from `HEAD` (entity tag, size, last-modified time), and read with ranged `GET`s that carry `If-Match` with the entity tag seen at open, copying each body into the caller's buffer and failing a body of the wrong length or range. Requests SHALL be signed with AWS Signature Version 4 when credentials are configured and sent unsigned otherwise; credentials SHALL come only from the plugin's configuration or the standard AWS environment variables. Every request SHALL be bounded by the configured timeout, retried only after a connection failure, `429`, `500`, `502`, `503` or `504` up to the configured attempt bound with a bounded back-off, and limited in number in flight per provider. A bucket name SHALL be DNS-compatible. No engine module SHALL depend on the plugin at run time; the support registry SHALL include its catalog when the module is present.

#### Scenario: Signing matches the documented example
- **WHEN** the S3 documentation's "GET Object" example request (bucket `examplebucket`, key `test.txt`, range `bytes=0-9`, 2013-05-24, `us-east-1`, the documented example key) is signed
- **THEN** the authorization header carries signature `f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41`

#### Scenario: A native database on an S3-compatible endpoint
- **WHEN** the native `benchmark-small` fixture is served by a path-style endpoint that verifies every request's signature, and opened at `s3://graphs/benchmark-small` through the public API
- **THEN** three queries return the rows of the local file, and no request fails its signature check

#### Scenario: A replaced object fails the next read
- **WHEN** the object is replaced (a new entity tag) after the source opened
- **THEN** the next read fails naming the location and the entity tag it was opened with

#### Scenario: Retries stay within their bound
- **WHEN** the endpoint answers `503` twice and then the object, and later answers `503` as often as the attempt bound allows
- **THEN** the first read returns the bytes and the second fails reporting the status
