# Proposal: adaptive prefixes fail over Bolt

Status: draft stub, from the benchmark analysis of 2027-01-02 (ladybug4j 53a9826); not implemented; unplaced.

## Why

In the benchmark run (`aws-all10-main`, SNB SF0.1 and SF1) ladybug4j answers bi1, bi4 and ic12 over
the Python API but fails them over `ladybug4j-bolt`. These queries are split into a one-row prefix
and a re-planned rest. `Connection` (around line 467) runs the prefix with the statement's result
format and reads it with `prefix.next()`; `ResultStream.next()` (line 93) throws
`the result is in the <format> format, not in Arrow batches` when that format is Bolt. The prefix is
internal and never reaches the client, so it must always run in the Arrow batch form, whatever the
client's format.

A second Bolt failure in the same run is not attributed: temporal ts6 fails over Bolt with an
`UnknownType` on a struct with tag `0x49` (`BoltValues.DATE_TIME`) while the benchmark client
negotiates `bolt_version="5.0"`. Check which DateTime struct each negotiated version expects
(legacy `F`/`f` before 5.0 and without the utc patch, `I`/`i` from 5.0) and whether the client or
the server is wrong; draft 353 (Bolt 4.4 / 5.5+) owns version breadth.

## What Changes (candidate)

1. Run the adaptive prefix in the internal batch format regardless of the statement's result format.
2. A Bolt server test that runs a query the adaptive path splits (a `bi4`-shaped fixture) and checks
   the records.
3. Attribute ts6's DateTime struct over Bolt 5.0; fix it here if it is a version-mapping defect,
   otherwise hand it to 353.

## Capabilities

### Modified Capabilities
- `main` adaptive execution; `bolt` value encoding

## Impact

`main` (`Connection`), `bolt`; SNB bi1, bi4, ic12 and temporal ts6 over Bolt.
