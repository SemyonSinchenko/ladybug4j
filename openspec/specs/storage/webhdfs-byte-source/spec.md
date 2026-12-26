# webhdfs-byte-source Specification

## Purpose

The optional `webhdfs` byte-source plugin: HDFS name nodes and Apache Ozone HttpFS gateways as read-only database locations, through the WebHDFS REST API with bounded retries and file-status snapshot pinning.

## Requirements

### Requirement: WebHDFS byte source plugin
An optional `webhdfs` module SHALL implement the byte-source interface for `webhdfs://host:port/path` (HTTP) and `swebhdfs://host:port/path` (HTTPS) through the WebHDFS REST API, which HDFS name nodes and Apache Ozone HttpFS gateways serve, with no dependency beyond the JDK and the storage SPI. It SHALL take versions and existence from `GETFILESTATUS` (file ID, length, modification time), refuse a directory, and read with `OPEN` at an offset and length, following the name node's redirect to a data node and failing a body of the wrong length. Authentication SHALL be simple (`user.name`) or a delegation token, from the plugin's configuration or `HADOOP_USER_NAME`. Every request SHALL be bounded by the configured timeout, retried only after a connection failure, `500`, `502`, `503` or `504` up to the configured attempt bound with a bounded back-off, and limited in number in flight per provider. No engine module SHALL depend on the plugin at run time; the support registry SHALL include its catalog when the module is present.

#### Scenario: A native database through WebHDFS
- **WHEN** the native `benchmark-small` fixture is served by a name node that redirects every `OPEN` to a data node, and opened at `webhdfs://host:port/graphs/bench/benchmark-small` through the public API
- **THEN** three queries return the rows of the local file

#### Scenario: Status, existence and directories
- **WHEN** the version of a file, the existence of a missing `.wal` sibling, the version of a missing path and the opening of a directory are requested
- **THEN** the file reports its length, modification time and file ID, the sibling does not exist, the missing path fails as not found, and the directory is refused as not a file

#### Scenario: A delegation token replaces the user name
- **WHEN** a configuration names both a user and a delegation token
- **THEN** requests carry only the token, and the configuration's text never shows it
