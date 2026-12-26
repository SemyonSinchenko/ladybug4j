# Proposal

Status: draft stub split from change 309 on 2026-12-26 (309 shipped the WebHDFS byte source with
simple authentication and delegation tokens).

Depends on: 309.

## Why

Production HDFS and Ozone clusters use Kerberos and run highly available name nodes (or Ozone
managers). The `webhdfs` plugin cannot authenticate with SPNEGO, fails on a standby name node's
`403 StandbyException`, and cannot read Ozone's native `ofs://`/`o3fs://` schemes.

## What Changes

- SPNEGO (Kerberos) authentication for `webhdfs`/`swebhdfs`, through the JDK's GSS-API (`java.security.jgss`) and a ticket cache or keytab named in the plugin's configuration; decide whether it stays JDK-only.
- Name-node failover: a list of name-node addresses per logical name service, retried on `StandbyException` and connection failures within the attempt bound.
- Decide whether Ozone's `ofs://`/`o3fs://` or HDFS's RPC `hdfs://` scheme justify the Hadoop client as an optional dependency of a separate plugin, against the footprint requirement, or stay out in favour of WebHDFS and the S3 gateway.
- Tests against a MiniKDC-free fake (SPNEGO negotiation recorded from a real exchange) and, maintainer-run, a real HDFS and Ozone cluster.

## Capabilities

### Modified Capabilities
- `storage/webhdfs-byte-source`.

## Impact

`webhdfs`; possibly a new plugin subproject with its own dependency allowlist.
