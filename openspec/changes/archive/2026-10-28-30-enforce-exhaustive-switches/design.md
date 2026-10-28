# Design

## Context

See proposal.md for motivation; the requirements are in
`specs/common/contract-surface/spec.md`.

- Change 25 audited every `default` label in main code at commit `9036582`:
  `data/defaults.tsv` of `2026-10-28-25-analyze-refactoring-opportunities`. It found 157
  labels plus 3 `if`/`else` chains: 95 `hides-exhaustiveness`, 32 `closed-primitive`,
  33 `open-domain`. Every open-domain row has an `int`, `char`, `String`, or `Object`
  selector. None has an enum or sealed selector.
- Changes 28 and 29 replaced part of the closed-primitive sites with contract tables
  (for example the `Codecs` switches now run over `CompressionType`). At the current
  HEAD, `grep -rnE "default ->|default:" --include=*.java */src/main/java` counts 127
  labels, including 2 in `benchmark`, which the change 25 table did not list. The
  file:line keys of `defaults.tsv` no longer match the tree.
- Change 25's Error Prone probe (report, "Error Prone probe") was VERIFIED: Error Prone
  2.51.0 runs on JDK 25 and Gradle 9.8.1. With only `MissingCasesInEnumSwitch` and
  `UnnecessaryDefaultInEnumSwitch` enabled it finds 0 sites. Neither check reports the
  pattern behind the hiding defaults (`case RED -> 1; default -> 0;` in a switch
  expression), nor any sealed-type pattern switch.
- `main` depends on every runtime module and its test task already receives the class
  directories of every subproject (`NativeProcessGateTest`). Architecture tests live in
  `main/src/test/java/.../main/architecture/`.
- `WalRecord` still carries a `Visitor`. Deleting it is change 25's REF-07, which has no
  number in the order table. This change converts the two `WalRecord` `instanceof`
  chains, but keeps the visitor.

## Goals / Non-Goals

**Goals:**
- Remove every `default` over an enum or sealed selector in main code, and make every
  enum switch statement name all constants.
- Make the three remaining audit chains pattern switches.
- Decode remaining closed raw codes once, then switch on the enum.
- Give open-domain defaults an explicit "unknown" or throwing outcome.
- Add a JDK-only gate that keeps it that way.

**Non-Goals:**
- Test sources, test fixtures, and generated sources (ANTLR, Janino output).
- REF-07 (delete `WalRecord.Visitor`), or any other REF candidate.
- `if` chains over enums or sealed types outside the three audited ones; the gate does
  not search for chains.
- Any change to observable results, diagnostics, support-matrix rows, or contract files.

## Decisions

### D1. The gate covers every enum and sealed selector, not only contract enums

The proposal and AGENTS.md name "a contract enum or a sealed type". The gate checks a
superset: any selector whose static type is an enum (project or JDK) or a sealed class or
interface.
- A non-contract enum such as `ScalarImplementation` or `ExpressionType` is as closed as a
  contract enum; change 25 classified its 12+13 defaults as `hides-exhaustiveness`.
- The test then needs no list of contract types, which would itself go stale.
- Alternative: check only types in the `contract` package and sealed types. Rejected:
  it leaves half of the hiding defaults unguarded and needs a type list.

### D2. Gate: javac Tree API analysis in a `main` architecture test, no allowlist

`ExhaustiveSwitchArchitectureTest` (in `main/.../architecture/`) runs
`JavacTask.analyze()` from `javax.tools.ToolProvider.getSystemJavaCompiler()` over the
`src/main/java` trees of every Java subproject:
- The classpath is the test runtime classpath. Options are `-proc:none`,
  `--add-modules jdk.incubator.vector`, and `--release 25`. The analysis writes no class
  files.
- A `TreePathScanner` visits `SwitchTree` and `SwitchExpressionTree`. It reads the
  selector's attributed type through `Trees`, and classifies it as enum, sealed (the
  `TypeElement` has permitted subclasses), or open.
- For an enum or sealed selector, a `default` label (`CaseTree` with a
  `DefaultCaseLabelTree`, including `case null, default`) is a violation. For a
  statement switch over an enum, the set of constant labels is compared with the enum's
  `ENUM_CONSTANT` elements, and missing names are reported.
- The report lists `path:line selector-type reason`, sorted, so a failure is
  reproducible and reviewable.
- `main/build.gradle.kts` passes the source roots as a system property, as it does for
  the class directories, and declares them as test inputs. Generated source directories
  are not included.
- A second test runs the same scanner over in-memory canary sources
  (`SimpleJavaFileObject`), so the gate cannot silently go blind.

There is no allowlist: change 25 found no legitimate default over an enum or sealed
selector, and every open-domain site has an open selector type. A future legitimate
case is not expected; if one appears, the maintainer decides through a spec delta.

Alternatives:
- Error Prone with the two named checks. Rejected on change 25's evidence: it enforces
  nothing here, and costs a build dependency and about +15 % compile time.
- A custom Error Prone check or a `-Xplugin` javac plugin. It would report at compile
  time, but needs a separately built Java plugin project with a lockfile and
  verification entries. That is more ceremony than one test.
- A bytecode scan. Rejected: a `default` arm is not reliably distinguishable from the
  synthetic `MatchException` arm javac adds to exhaustive switches.
- A regex source scan. Rejected: it cannot know the selector's type.

### D3. Conversion rules per site

Each site from the fresh inventory (task 1.1) gets one of these treatments; change 25's
`change_30_action` column is the starting judgment:
- **Enum default:** list the remaining constants explicitly, with the same result the
  default produced. A `throw` default keeps its exception type and message for the
  listed constants, so diagnostics are unchanged.
- **Sealed pattern default:** add one case per remaining permitted subtype. Where guards
  forced the default, add an unguarded case per subtype after the guarded ones.
- **Statement switch over an enum:** list missing constants with `{}`, or turn it into a
  switch expression when it computes a value.
- **Closed raw code:** decode once at the read boundary through the contract enum's
  existing lookup (unknown code → the existing `FormatException` text), then switch on
  the enum. The 5 `ColumnPredicate` codes become a package-private storage enum
  carrying the native `ExpressionType` code (no contract table: change 25 marks them
  decoder-local).
- **Open domain:** keep the `default`. If it returns a closed-domain member (the 1-byte
  copy in `JoinPayloads` and `RowBuffer`), make that case explicit and let the default
  throw. Otherwise the default must already throw or return an "unknown" value
  (`CODE<n>` rendering, `null`/empty for a lookup miss).
- **`if`/`else` chains** (`WalInspector.hasOpaqueVector`, `WalInspect.renderRecordLine`,
  and `PlanPrinter.rewriteFields` over `LogicalOperator`): rewrite as pattern switches
  with no `default`.

### D4. Hot paths

The touched per-row sites are the width switches in `JoinPayloads` and `RowBuffer`.
Adding an explicit `case 1` and a throwing default leaves the generated code shape the
same: the common cases are unchanged, and the throw path builds its message only on
failure. The existing allocation-budget tests for hash join and row buffers must stay
green; no JMH run is needed because the instruction stream for valid widths is
unchanged. If a width can be validated once at payload construction instead, prefer
that and keep the per-row switch over validated values.

## Risks / Trade-offs

- [Analyzing every module's sources in one test adds build time] → It runs once in
  `main:test`; measure it in the implementation and record the time in tasks. If it
  exceeds about 60 s, split the analysis per module.
- [Listing constants by hand can change behavior if a constant is put in the wrong arm]
  → Each converted arm reproduces exactly what the `default` produced for those
  constants; the module tests, goldens, and differential tests pin the results.
- [javac Tree API (`com.sun.source`) is JDK-specific] → It is exported by the
  `jdk.compiler` module and stable across JDK releases; the build pins JDK 25.
- [A selector of a JDK enum (e.g. `TimeUnit`) is also checked] → Intended (D1); such
  switches in main code must list constants too.
- [Raw-code decoding moves error points] → The boundary decode reuses the existing
  lookup and diagnostic text; the fixture tests that assert error text must pass
  unchanged.
