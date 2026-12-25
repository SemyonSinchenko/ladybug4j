# Proposal

Draft stub (2026-12-24, maintainer request: the server is "only server": a conventional Spring Boot application with
HTTPS/TLS, integrations and connection handling, while the core, the S3/HDFS plugins and the Bolt plugin exist
independently of it); the maintainer places it in the order table.

Depends on: 204-add-bolt-protocol-plugin, 205-admit-concurrent-sessions-under-one-memory-budget; optionally
202-add-s3-byte-source-plugin and 203-add-hdfs-byte-source-plugin.

## Why

The core stays a small, dependency-light, embeddable engine. Multi-client operation needs the usual server equipment:
listeners and TLS, authentication back-ends, authorization, configuration, health and metrics, logging, packaging.
Java frameworks supply most of it. The server's per-request overhead is not on the critical path next to network,
serialization and execution, so a mainstream framework is acceptable here.

## What Changes

- A separate subproject and distribution, a Spring Boot application, that wires the core with the plugins selected
  by configuration.
- Bolt listeners over TCP and WebSocket, with TLS. Connection limits, idle timeouts and graceful shutdown that
  drains or cancels streams.
- Authentication back-ends plugged into the Bolt plugin's callback: LDAP or Active Directory, OIDC/JWT, static users
  for development. Authorization of databases and procedures as the design defines.
- Configuration: databases to open, with their storage provider and byte source; memory budget; admission limits
  (205); plugin settings, including credentials for S3 and HDFS.
- Operations: health and readiness endpoints, metrics from the engine's diagnostics, structured logs, container
  image.

## Non-goals

- Engine behaviour of any kind: the server only wires and configures.
- Writes and clustering.

## Policy note for the design

AGENTS.md's small-dependency product requirement covers the engine and its plugins. The server distribution is
exempt by this request (2026-12-24). Its dependencies stay out of the core's `runtime-dependencies.json` and jar
budgets and get a manifest of their own.

## Impact

New subproject and distribution; `Makefile` targets to build and run it. No core module depends on it.
