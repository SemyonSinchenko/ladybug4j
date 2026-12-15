# Proposal

Depends on: 004-generate-per-type-kernel-families, 014-add-public-api-and-jpms-modules.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

Maintainer decision 3 asks for a Spark-like public SPI for functions, with built-ins registered
through the same SPI. The function set is closed today:

- `ScalarImplementation` is an enum of 164 constants (1,061 lines); `KernelDescriptors.java` (3,173
  lines) and `FunctionRegistry.java` (2,221 lines) are hand-maintained tables keyed by upper-cased
  native names (`function/registry` "Function registry descriptors"). "Registry and definition versions are pinned"
  fails the build on any registry change until a version constant changes.
- `codegen/kernel-emitter` generates interpreter kernels at build time only, which assumes every
  definition is known when the jar is built.
- `architecture/engine-contracts` (from `ladybug-contracts` spec:95) forbids "arbitrary user-defined
  functions"; maintainer decision 4 relaxes this when built-ins use the same SPI.
- The shape that exists is already a good SPI: a per-value static definition method, a companion
  failure method, a null rule and a fusable-reason descriptor. In the 104 spike C2 inlined such
  definitions with 730 inline decisions and 0 refusals (AWS JMH, one thread), and since 151.1 fused
  stages `invokestatic` them. The "checked definition shape" (one return, no `new`, `switch`,
  `throw` or lambda; change 105) was an inlining aid for Janino-era stages; for plugins only
  no-allocation and no-throw still matter.
- Kernel-body fingerprints are extracted from formatted source (a recorded trap: format first, then
  pin), which cannot work for plugin classes.
- The stage cache key misses inputs: semantic settings and `maxSourceChars` (135.24 follow-up) and
  `VectorOps.VERSION`; change 124 I8 showed what happens when a key misses a type input (MS and SEC
  timestamps shared a class).
- Change 135.25 D4 sketched `CALL_UDF` with a Java body compiled at registration through
  `javax.tools`; the maintainer raised UDFs with a Java or Groovy body on 2026-11-23. Janino is gone
  (151.1: ClassFile compile 75-83x faster), so that path needs a new design.

## What Changes

- A public scalar function SPI shaped like today's definitions: static primitive methods, a
  descriptor (signature, null rule, determinism, errors, fusability) and a companion failure
  method. Overload resolution covers registered functions.
- Open the closed implementation enum and registry; built-ins register through the SPI.
- Interpreter kernels for registered definitions generated at load time through the same emitter,
  or a generic MethodHandle loop; the design measures both against build-time kernels.
- Fingerprints from bytecode instead of source; every plugin's fingerprint and version, and the
  missing settings, in the stage cache key.
- Plugin definitions called from generated stages stay within the generated-code safety rules
  (typed constant slots, no user text in emitted code); the design states the trust model.
- Optional: an idea record for `javax.tools` UDFs, not an implementation.

## Non-goals

- Aggregate and table functions (019); new built-in functions (026).

## Capabilities

### Modified Capabilities
- `function/registry`: open registry, SPI descriptors, registration, fingerprints.
- `codegen/kernel-emitter`: load-time interpreter kernels, definition-shape check at registration.
- `codegen/fused-stages`: complete cache key.
- `binder/query-binding`: overload resolution over registered descriptors.
- `architecture/engine-contracts`: plugins allowed when built-ins use the same SPI.
- `main/client-session`: function registration through database options.

## Impact

`function`, `expression` (generator), `codegen`, `binder`, `main`, `build-logic`.
