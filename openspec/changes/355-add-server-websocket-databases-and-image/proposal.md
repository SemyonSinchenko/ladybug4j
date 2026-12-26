# Proposal

Draft stub from change 314 (2026-12-26): the minimal server serves one database over Bolt TCP.

## Why

Browser tools (Neo4j Browser, Bloom-like clients) speak Bolt over WebSocket; deployments want
several databases from one process, remote databases with credentials, structured logs and a
container image.

## What Changes

- Bolt over WebSocket (binary frames carrying the same chunked stream), on the HTTP port or its own.
- Several named databases; Bolt `db` in `BEGIN`/`RUN` selects one, `SHOW DATABASES` lists them; the
  memory budget shared across them waits for change 316.
- Byte-source plugins (S3, HDFS) on the server class path, with their settings and credentials from
  the server configuration.
- Structured (JSON) logs and a container image built from the distribution.

## Impact

`server`, the `bolt` plugin's database selection.
