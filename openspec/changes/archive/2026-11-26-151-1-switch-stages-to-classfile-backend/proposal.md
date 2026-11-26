# Proposal

Depends on: 135-22-spike-compile-cost-and-tiering (archived: the ClassFile prototype and its compile-cost
measurements); 135-25-decide-night-spike-findings (design D4). Added by the maintainer on 2026-11-23
from change 135.25. On 2026-11-26 the maintainer adopted it and moved it before change 150.0, so that
the measurement campaign measures the backend that stays; it no longer waits for change 151.

## Why

Change 135.22 measured the stage compilers (its design D2): Janino takes 120-170 ms per region, the JDK
ClassFile API (`java.lang.classfile`, final since JDK 24) 13-20 ms; C2 then takes 50-140 ms per generated
class on either backend, and steady state is equal (ClassFile / eager 0.976-1.024). ClassFile removes a
third-party compiler from the runtime and shortens the interpreted tail of every region that crosses the
measured-time trigger of change 151.2. The prototype covered 272 of 352 unflat descriptors; 128-bit,
flat, `CASE` and vector-flavor regions fell back to Janino, so it could not replace Janino as it was.

## What Changes

- **ClassFile backend for every generated stage:** the kernel emitter emits bytecode through
  `java.lang.classfile` from validated stage IR; operations call their per-value definition methods
  (static, inlinable by C2) instead of inlining definition source text. The same stage IR, cache key,
  constant slots, borrowing ABI, deferred first-error protocol and hidden-class definition as today.
- **Coverage gaps of the prototype closed:** 128-bit (word-split) regions, flat-input regions, fused
  `CASE` regions, and the vector-flavor regions of change 151.3 when it follows. No region falls back
  to another compiler; a region the backend cannot emit stays on the build-time kernels, visible in
  diagnostics.
- **Janino removed:** the dependency, its version pin in the baseline spec, the production-flag access
  test for Janino-compiled stages, and the smoke driver's Janino wording; the build-time kernel
  generation keeps whatever it uses today unless it also moves.
- **Tests:** the existing generated-vs-interpreted differential suites run on the new backend; a
  coverage test asserts every descriptor the Janino backend compiled today is emitted; bytecode budget
  per stage method checked; compile time per region reported in the explain/profile output as today.
- **Measurement (AWS, change 135.22 kit):** compile time per region and time to first generated batch,
  steady state eager / interpreted on temporal medium, typed medium and large, LDBC SF1, against the
  Janino backend in the same session.

## Gate

Kept when steady state is within the noise rule of the Janino backend on every cell set and compile
time per region drops by at least 5x; otherwise the change is reverted and Janino stays.

## Non-goals

- User-defined functions. A UDF needs a source compiler regardless of the stage backend (`javax.tools`
  or Janino), runs arbitrary code in the database process (no SecurityManager since JDK 24), and
  contradicts the rule that no user text enters generated source; it is a later change of its own with
  an explicit opt-in capability and its safety requirement.
- A GraalVM native image. Neither backend can define classes in a native image; an interpreter-only
  native image needs the code-generation path unreachable or excluded at build time. This change only
  notes the feasibility; it builds no image.
- Startup time through the JDK AOT cache (Project Leyden).
- New regions or operations.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/kernel-emitter`: "Fused stages inline the definition bodies", "Plain Java generated stages"
  (bytecode instead of source).
- `codegen/query-specific-simd`: "Trusted generated source" (emitted bytecode), "Visible compilation
  failure".
- `project/baseline`: the Janino pin and the Janino access and smoke scenarios.

## Impact

`codegen`, `function` (test dependency), `spike` (Janino use), `gradle/libs.versions.toml`, the remote
kit (measurement cells).
