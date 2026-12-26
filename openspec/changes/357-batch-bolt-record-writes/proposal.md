# Proposal

Draft stub from the server-versus-in-process measurement after change 315 (2026-12-26). Unplaced.

## Why

On 2026-12-26, a measurement on AWS c7i.4xlarge host A covered the following setup:

- Host: Xeon 8488C, 16 vCPU.
- CPU idle states: C1E and C6 disabled during the run.
- Data: LDBC SNB SF1.
- Engine: `threads=12`, pinned to cpus 0-11.
- Clients: pinned to cpus 12-15, on one connection.
- Runs: two passes of 15 measured runs each, after warm-up.

For `MATCH (c:Comment) RETURN c.ID, c.length` (2,052,169 rows), the median times were:

| path | median |
|---|---|
| in-process Arrow units | 5.9-6.0 ms |
| in-process `bolt` units, encoded but not sent | 14.2-14.6 ms |
| server to a minimal socket client that skips records without decoding, `PULL n=-1` | 52.7 ms |
| same client, `PULL n=1000` (the drivers' default fetch size) | 114-115 ms |

The server JFR profile (`profile` settings, 4,748 execution samples) put the session thread's send
loop on top: `BoltConnection.unitInHand` held 825 samples, on line `while (current.unit == null ||
...)`, called once per record from `nextRecord`.

`nextRecord` writes one framed record per `OutputStream.write` call, even though a unit's records
are contiguous framed bytes. Its own comment says it sends every record the pull still wants at
once. Each record therefore costs a loop test, a closed-unit check and a locked
`BufferedOutputStream.write`. All of that runs on the one session thread, while the engine's twelve
workers encode in parallel.

Drivers do not see this today. Their own decoding dominates:

| client | median for the 2M rows | client CPU per cell | server CPU per cell |
|---|---|---|---|
| Neo4j Java driver 6.5.0 | 1.17-1.20 s | 45.6 s | 3.0 s |
| Neo4j Python driver 6.4.1 | 22.8-23.4 s | 137 s | 2.0 s |
| Python driver with `neo4j-rust-ext` | 20.6 s | 121 s | 1.9 s |

## What Changes

- `PULL` writes the run of records it still wants from one unit with one `write` call (whole unit
  for `n=-1`, the remaining `n` otherwise), and the comment matches the code.
- Measure again with the same minimal client at `n=-1` and `n=1000`, against a HEAD-vs-HEAD noise
  cell, at least four runs per cell, on the maintainer's hosts. Keep the change only on a measured
  win.
- `PULL n=1000` costs about 60 ms more than `n=-1` over 2,052 round trips, roughly 30 µs per
  round trip. Check whether answering `has_more` without waiting for the next unit, and flushing
  once per `PULL`, leaves anything to win.

## Capabilities

### Modified Capabilities
- `bolt/protocol`: only if the record-batching behaviour needs a scenario.

## Impact

`bolt` (`BoltConnection`); measurement only for `server`.
