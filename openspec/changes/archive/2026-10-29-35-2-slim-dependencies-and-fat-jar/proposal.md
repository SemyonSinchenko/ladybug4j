# Proposal

Depends on: 35-1-mid-run-follow-ups.

## Why

The Python package and the TUI (changes 39–42) need one self-contained jar to vendor.
Today the runtime classpath of `:main` is about 24 MB of jars. About two thirds of that
is not needed at runtime:

- **ANTLR tool leak (about 15.8 MB).** The Gradle `antlr` plugin makes the parser's
  `api` configuration extend `antlr`. The whole ANTLR *tool*, which only generates the
  parser at build time, therefore reaches the runtime classpath, and with it ICU4J
  (14 MB), StringTemplate 4, the ANTLR 3 runtime and treelayout. At runtime the parser
  only needs `antlr4-runtime` (about 0.3 MB).
- **`com.fasterxml.jackson.datatype:jackson-datatype-jsr310`** is used only by Arrow's
  `ObjectMapperFactory`, which renders list/map values as JSON in `toString`. Ladybug4j
  never calls it.
- **`commons-codec`** is used only by Arrow's `JsonFileReader` and `JsonFileWriter`, the
  Arrow JSON integration format. Ladybug4j never calls them.

Jackson databind, core and annotations stay: Arrow's `Schema` builds an `ObjectMapper`
when the class loads. Flatbuffers and `arrow-format` stay, because Arrow IPC needs them
for spilling (changes 48–51).

No rule stops a new transitive dependency from arriving silently.

## What Changes

- **Remove the leaks.**
  - The parser's runtime classpath contains `antlr4-runtime` and not the ANTLR tool.
    Grammar generation and its byte-identical reproducibility check are unchanged.
  - `jackson-datatype-jsr310` and `commons-codec` are excluded by explicit Gradle
    exclusion rules, each with its reason next to the rule.
  - Dependency lockfiles are regenerated.
- **Runtime dependency allowlist.**
  - A committed list of every external artifact allowed on the runtime classpath of
    the distributable, with the reason each is needed.
  - A check in `./gradlew check` fails when the resolved runtime classpath adds or
    loses an artifact without an update to the list.
  - The list is also recorded in `build-manifest.json`.
- **Fat jar.**
  - One Gradle task builds `ladybug4j-<version>-all.jar` from `:main`'s runtime
    classpath:
    - `Main-Class` is the existing `Launcher`;
    - `Multi-Release: true` is kept, because Jackson is a multi-release jar;
    - the `Add-Opens` and `Enable-Native-Access` manifest attributes cover the options
      that `java -jar` reads from the manifest;
    - `META-INF/services` entries are merged;
    - duplicate files resolve deterministically.
  - The build is reproducible: fixed file order and timestamps.
  - Whether it uses a plain Gradle `Jar` task or a pinned Shadow plugin is a design
    decision of this change.
  - No automatic class minimization. Arrow loads its allocation manager by class name,
    and generated stages refer to classes by name.
  - **License obligations.** The jar carries `LICENSE`, `THIRD_PARTY_NOTICES.md`,
    `licenses/` and every bundled artifact's own `LICENSE` and `NOTICE`.
  - **Size budget.** A check fails when the jar exceeds a recorded budget. The budget
    is set from the measured size after this change, with small headroom, and raising
    it is a reviewed edit.
- **Startup flags.** `--add-modules jdk.incubator.vector` cannot be set from a jar
  manifest. The `Launcher`'s existing startup validation reports the exact missing
  options. The same option list is the one change 37 publishes for launchers.
- **Tests.**
  - A bounded smoke test starts a separate JVM on the fat jar alone. That is a `java`
    process, not a native binary. It:
    - prints `--version` and `--support-matrix`;
    - runs one query on a committed fixture with a generated stage compiled by Janino;
    - exports the result through the Arrow C stream.
  - This catches classes that are missing after exclusion.
  - The allowlist and size-budget checks run in `check`.

## Non-goals

- Bundling or `jlink`ing a Java runtime.
- AOT or CDS startup caches.
- The Python wheel layout (change 39 vendors this jar).
- Shading or relocating packages.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `project/baseline`: the dependency allowlist, the fat-jar artifact, its size budget
  and its smoke test.

## Impact

Build scripts (`parser`, `main`, root, and possibly `build-logic`), lockfiles,
`build-manifest.json` and license files. Support-matrix delta: none.
