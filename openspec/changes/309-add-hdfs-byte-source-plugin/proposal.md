# Proposal

Draft stub (2026-12-24, maintainer request); the maintainer places it in the order table.

Depends on: 201-add-byte-source-spi-for-remote-storage; 308-add-s3-byte-source-plugin (first plugin, which fixes the
pattern).

## Why

Hadoop-ecosystem deployments keep graph and lakehouse data in HDFS or Apache Ozone. A byte source for `hdfs://` lets
the same format providers read it; the maintainer asked for Ozone too (2026-12-26), which offers the
Hadoop-compatible `ofs://` and `o3fs://` schemes and an S3 gateway (reachable through 308).

## What Changes

- A separate plugin subproject implementing the byte-source SPI for `hdfs://`. The design chooses between:
  - the Hadoop client, which is heavy, carries a large transitive dependency tree, may need native libraries for
    some codecs, and must stay pure-JVM;
  - WebHDFS over HTTP, which is lighter but slower.
- Ozone through its Hadoop-compatible schemes in the same plugin, if the chosen client serves them; otherwise
  through the S3 gateway and 308, decided and tested here.
- Kerberos and delegation tokens through the plugin's configuration only.
- Snapshot identity from file length plus modification time, or from HDFS snapshots, together with the refusal rules
  of 201.

## Non-goals

- Writes; HDFS-specific short-circuit reads unless the design measures a need.

## Impact

New plugin subproject with its own dependency allowlist.
