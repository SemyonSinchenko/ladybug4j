# Proposal

## Why

An initial binary-compatibility claim must include Ladybug’s WAL family, even though benchmark databases are clean and Java recovery/writes are not required. A framing-only guess is unsafe: checksum mode, transaction boundaries, record lengths, and torn tails determine whether bytes can be trusted.

## What Changes

- Re-derive the WAL grammar, record type values, checksum coverage/algorithm, transaction framing, commit boundary, checkpoint marker, and record payload shapes from tag `v0.21.1`; do not carry post-`v0.21.1` owner trailers or bundle rules into version 47.
- Implement a bounded read-only WAL scanner for active/frozen WAL paths recognized by that tag. Parse the header and every length-delimited record while preserving exact byte offsets.
- Port the native checksum algorithm literally with unsigned 64-bit wraparound and golden tests for checksum enabled/disabled, tails, corruption, and each alignment remainder.
- Decode transaction control and all fixed primitive record fields needed to identify target table/column/row counts. Represent value payloads with a format-layer `SerializedLogicalType`/`SerializedValueVector` model that owns no execution buffers and depends only on stage-03 bounded readers. Decode primitive values when their wire type is established; preserve other valid record payloads as typed bounded opaque data with support status. Stage 06 may map supported serialized types into catalog types, and stage 05 execution `ValueVector` is never a dependency of WAL inspection.
- Identify the last fully decoded committed transaction and distinguish a torn/uncommitted tail. Inspection reports what native recovery would consider but never truncates or replays.
- Define `WalRecord`, visitor, replay-plan, and `WalReplayer` contracts in the native-shaped storage layer. `WalReplayer`, shadow application, checkpoint cleanup, and durable mutation remain side-effect-free placeholders that throw before touching files.
- When query open encounters a WAL or shadow artifact, default to refusal with a diagnostic explaining that W0 read compatibility does not imply recovery. An explicit `wal inspect` command may parse WAL artifacts only. Read-only shadow parsing, shadow application, and cleanup are deferred placeholders; no W0 or F0 claim includes shadow support.
- Add fixtures for every `v0.21.1` record type, supported/unsupported logical values, checksum modes, committed/uncommitted/torn transactions, unknown type, impossible length, and corrupt checksum.
- Add a CLI `wal inspect` command with stable JSON and compatibility-level output.

Acceptance requires W0 inspection to agree with native fixture boundaries/checksums and no WAL/shadow code path to mutate, delete, rename, or truncate an artifact. W0 is reported separately from the prerequisite F0 claim and makes no shadow parsing or recovery claim.

## Capabilities

### New Capabilities
- `storage/wal-read`: Read-only validation and inspection of Ladybug `v0.21.1` WAL framing, checksums, records, and commit boundaries.

### Modified Capabilities
None.

## Impact

Adds WAL serializers/models/inspection and compatibility claims while intentionally leaving replay, checkpoints, recovery, and writes as explicit placeholders.
