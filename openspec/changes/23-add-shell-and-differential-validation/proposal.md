# Proposal

## Why

The prototype needs a human-usable Cypher entry point and a machine-stable protocol for correctness and benchmark harnesses. Native Ladybug must remain the semantic oracle, including randomly generated clean database files read by Java.

## What Changes

- Implement a minimal `ladybug4j` shell that opens a `v0.21.1` database read-only, accepts semicolon-terminated Cypher, prints results/errors, and supports clean exit, version/support matrix, `EXPLAIN`, `EXPLAIN CODEGEN`, and output-mode commands.
- Provide human table output and deterministic JSON/NDJSON mode. Machine mode emits unambiguous request IDs/completion markers so a Python harness can time commands without parsing prompts.
- Render byte strings to Java strings only at the output boundary with explicit UTF-8 validation/replacement behavior matching the result contract.
- Refuse unsupported storage versions, platform geometry, pending WAL/shadow recovery, unsupported indexes/codecs/types, and write statements with precise compatibility/feature diagnostics.
- Extend the stage-01 minimal native-oracle runner into a Python differential harness pinned to Ladybug `v0.21.1`. It builds/closes/checkpoints temporary databases through native Ladybug, runs validation queries natively, opens the same files in Ladybug4j, and compares canonical schemas, values, nulls, multiplicity, and ordering only where specified. Native queries whose text matters (column names, error messages, escapes) run through the released `liblbug` library rather than the `lbug_cli` shell, which preprocesses input (stage 11, design D7); the stage-11 `tools/generate-parser-fixtures.py` runner is the starting point.
- Implement reproducible seeded generation of small benchmark-shaped schemas, node/relationship data, directions, nulls, ASCII/non-ASCII strings, dates, degrees, duplicate paths, indexes, and supported read queries.
- Preserve every fuzz failure as seed, generated DDL/data/query script, database/manifest or reproducible builder, native result/error, Java result/error, plans, and support versions. Add minimized regressions to the permanent corpus.
- Run fixed differential tests for all 30 LDBC-derived queries and corruption/unsupported-feature tests for format/WAL/index readers.
- Run each fixed/fuzz corpus in scalar mode first and generated mode second. A generated mismatch reports both plans and automatically remains a correctness failure rather than silently accepting scalar output.
- Verify allocator/page pins/cache class loaders return to configured baselines after success, error, cancellation, and result close.

Acceptance requires the complete fixed suite plus the reviewed seeded fuzz budget to pass against native Ladybug in scalar and generated modes, with reproducible artifacts for any failure.

## Capabilities

### New Capabilities
- `tools/shell-validation`: Read-only Cypher shell, stable harness protocol, native-oracle differential suite, seeded database/query fuzzing, and leak validation.

### Modified Capabilities
None.

## Impact

Adds the user/automation entry point and the principal semantic acceptance gate for storage, indexes, language, planning, scalar execution, and generated execution.
