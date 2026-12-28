# Proposal: Bound the C2 compile latency of fused stages

Status: draft stub from change 420 (2026-12-28); scope to be designed.

## Why

Once change 420 let custom/boolean b7 fuse its filter region, the generated `run0` method came to
4,551 bytecode bytes. On the laptop (SNB SF0.1, eager mode, one JVM that also ran the
interpreted connection), C2 took about 10-15 s to compile it in some processes: from 7.9 s to
19.8 s after start in one, about 10 s in another. Until C2 finished, the stage ran as profiled C1
code, at about 165-175 ms per query instead of 18-20 ms; the interpreted path took about 27 ms.
In other processes C2 finished within the first rounds. The sampled hot frames during the slow
phase were `AbstractMemorySegmentImpl.checkEnclosingLayout` / `isAlignedForElement`, which C2
inlines (force-inline) but C1 does not, under `GeneratedRegionState.evaluateBatch`.

A benchmark whose warm window ends before C2 finishes measures eager mode at several times the
interpreted time. Draft 411 (hybrid execution as the default) needs this fact: a generated stage
should replace the interpreter only once it is C2-compiled, or stages must stay small enough
for C2 to compile quickly.

## What Changes

- Measure C2 compile time against the generated method's bytecode size and column count (with
  `-XX:+PrintCompilation` and JFR `jdk.Compilation`), on the laptop and on AWS.
- Choose a measured cap: split regions or methods below the size where C2 time explodes, or keep
  the interpreted binding until the generated method has a C2 nmethod (draft 411's switch).
- Record the measured scope.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` (bytecode budget, binding switch)

## Impact

`codegen`; interacts with drafts 411 and 413.
