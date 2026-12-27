package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.architecture.DependencyScanner.ClassFileRef;
import java.io.IOException;
import java.io.InputStream;
import java.lang.module.ModuleDescriptor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The public surface is what the module descriptors export unqualified: the {@code api} package of
 * {@code main}, whose public signatures name no engine type besides the SPIs; the {@code spi}
 * packages; and the unstable model packages the SPIs exchange (requirement "Plugin registration").
 */
class ModuleExportsTest {

  private static final String PREFIX = "io.github.semyonsinchenko.ladybug4j.";

  /** Each project's unqualified exports; every other export is qualified to named modules. */
  private static final Map<String, Set<String>> UNQUALIFIED_EXPORTS =
      Map.ofEntries(
          Map.entry("main", Set.of(PREFIX + "api")),
          Map.entry("optimizer", Set.of(PREFIX + "optimizer.estimate", PREFIX + "optimizer.spi")),
          Map.entry("planner", Set.of(PREFIX + "planner.plan")),
          Map.entry("binder", Set.of(PREFIX + "binder.bound", PREFIX + "binder.spi")),
          Map.entry("parser", Set.of(PREFIX + "parser.model")),
          Map.entry("catalog", Set.of(PREFIX + "catalog")),
          Map.entry("processor", Set.of(PREFIX + "processor.spi")),
          Map.entry("storage", Set.of(PREFIX + "storage.model", PREFIX + "storage.spi")),
          Map.entry("function", Set.of(PREFIX + "function.model", PREFIX + "function.spi")),
          // Byte-source plugins export their provider and configuration.
          Map.entry("s3", Set.of(PREFIX + "s3")),
          Map.entry("webhdfs", Set.of(PREFIX + "webhdfs")),
          // The optional Arrow Java adapter exports its one reader entry point.
          Map.entry("arrow", Set.of(PREFIX + "arrow")),
          // The optional Bolt plugin exports its session, format and authenticator.
          Map.entry("bolt", Set.of(PREFIX + "bolt")),
          Map.entry(
              "common",
              Set.of(
                  PREFIX + "common.types",
                  PREFIX + "common.compat",
                  PREFIX + "common.contract",
                  PREFIX + "common.vector",
                  PREFIX + "common.memory")));

  /** Non-JDK packages an SPI signature may name besides the unqualified exports. */
  private static final List<String> SPI_EXTERNAL_ALLOWED = List.of("java/", "org/apache/arrow/");

  /** Non-JDK packages a public API signature may name besides the API's own. */
  private static final List<String> API_EXTERNAL_ALLOWED =
      List.of("java/", "org/apache/arrow/memory/", "org/apache/arrow/vector/ipc/");

  /**
   * Requirement "Engine-owned native memory": only the optional adapter and the benchmark tool,
   * both Arrow C Data consumers, require Arrow Java.
   */
  @Test
  void noEngineModuleRequiresArrowJava() throws IOException {
    Set<String> offenders = new TreeSet<>();
    for (String project : projects()) {
      if (project.equals("arrow") || project.equals("benchmark")) {
        continue;
      }
      for (ModuleDescriptor.Requires requires : descriptor(project).requires()) {
        if (requires.name().startsWith("org.apache.arrow")) {
          offenders.add(project + " -> " + requires.name());
        }
      }
    }
    assertEquals(Set.of(), offenders);
  }

  @Test
  void theUnqualifiedExportsAreTheApiTheSpisAndTheirModel() throws IOException {
    Map<String, Set<String>> actual = new TreeMap<>();
    for (String project : projects()) {
      ModuleDescriptor module = descriptor(project);
      Set<String> unqualified = new TreeSet<>();
      for (ModuleDescriptor.Exports exports : module.exports()) {
        if (!exports.isQualified()) {
          unqualified.add(exports.source());
        }
      }
      if (!unqualified.isEmpty()) {
        actual.put(project, unqualified);
      }
    }
    assertEquals(new TreeMap<>(UNQUALIFIED_EXPORTS), actual);
  }

  @Test
  void apiSignaturesNameNoEngineType() {
    Path classes = Path.of("..", "main", "build", "classes", "java", "main");
    String api = (PREFIX + "api").replace('.', '/') + "/";
    Set<String> offenders = new TreeSet<>();
    int publicTypes = 0;
    for (ClassFileRef ref : DependencyScanner.classesOf(classes.resolve(api))) {
      if (ref.publicApiReferences().isEmpty()) {
        continue;
      }
      publicTypes++;
      for (String target : ref.publicApiReferences()) {
        String element = DependencyScanner.arrayElementType(target);
        if (element == null
            || element.startsWith(api)
            || isSpi(element)
            || API_EXTERNAL_ALLOWED.stream().anyMatch(element::startsWith)) {
          continue;
        }
        offenders.add(ref.internalName() + " -> " + element);
      }
    }
    assertTrue(publicTypes >= 8, "only " + publicTypes + " public api types found");
    assertEquals(Set.of(), offenders, "engine types in public api signatures");
  }

  @Test
  void spiSignaturesNameOnlyTheApiTheSpisTheirModelAndTheJdk() throws IOException {
    Set<String> exported = new TreeSet<>();
    for (Set<String> packages : UNQUALIFIED_EXPORTS.values()) {
      for (String name : packages) {
        exported.add(name.replace('.', '/') + "/");
      }
    }
    Set<String> offenders = new TreeSet<>();
    int spiTypes = 0;
    for (var entry : UNQUALIFIED_EXPORTS.entrySet()) {
      for (String name : entry.getValue()) {
        if (!name.endsWith(".spi")) {
          continue;
        }
        String path = name.replace('.', '/') + "/";
        Path classes = Path.of("..", entry.getKey(), "build", "classes", "java", "main");
        for (ClassFileRef ref : DependencyScanner.classesOf(classes.resolve(path))) {
          spiTypes++;
          for (String target : ref.publicApiReferences()) {
            String element = DependencyScanner.arrayElementType(target);
            if (element == null
                || exported.stream().anyMatch(prefix -> inPackage(element, prefix))
                || SPI_EXTERNAL_ALLOWED.stream().anyMatch(element::startsWith)) {
              continue;
            }
            offenders.add(ref.internalName() + " -> " + element);
          }
        }
      }
    }
    assertTrue(spiTypes >= 2, "only " + spiTypes + " spi types found");
    assertEquals(Set.of(), offenders, "spi signatures naming unexported engine types");
  }

  /**
   * The storage SPI lends memory, semi masks, index probe contexts and temporal windows as its own
   * interfaces: its signatures name no type of the {@code storage} package and none of the engine's
   * memory governance types, and every other storage type they name is a model type.
   */
  @Test
  void storageRuntimeObjectsCrossTheSpiAsInterfaces() {
    Path classes = Path.of("..", "storage", "build", "classes", "java", "main");
    String storage = (PREFIX + "storage").replace('.', '/') + "/";
    String spi = storage + "spi/";
    String model = storage + "model/";
    String memory = (PREFIX + "common.memory").replace('.', '/') + "/";
    Set<String> governance =
        Set.of(memory + "MemoryGovernor", memory + "MemoryScope", memory + "MemoryManager");
    Set<String> offenders = new TreeSet<>();
    int spiTypes = 0;
    for (ClassFileRef ref : DependencyScanner.classesOf(classes.resolve(spi))) {
      spiTypes++;
      for (String target : ref.publicApiReferences()) {
        String element = DependencyScanner.arrayElementType(target);
        if (element == null) {
          continue;
        }
        boolean storageType =
            element.startsWith(storage) && !inPackage(element, spi) && !inPackage(element, model);
        if (storageType || governance.contains(element)) {
          offenders.add(ref.internalName() + " -> " + element);
        }
      }
    }
    assertTrue(spiTypes >= 10, "only " + spiTypes + " storage spi types found");
    assertEquals(Set.of(), offenders, "storage spi signatures naming engine runtime types");
  }

  /**
   * Every engine type reachable from a public {@code spi} type, through supertypes, permitted
   * subclasses, public nested types and public or protected member signatures and exceptions, lies
   * in an unqualified export.
   */
  @Test
  void theSpiClosureStaysInsideTheUnqualifiedExports() throws IOException {
    Map<String, ClassFileRef> classes = allClasses();
    Set<String> exported = new TreeSet<>();
    for (Set<String> packages : UNQUALIFIED_EXPORTS.values()) {
      exported.addAll(packages);
    }
    Map<String, String> reachedFrom = closure(classes, false);
    Set<String> offenders = new TreeSet<>();
    for (var entry : reachedFrom.entrySet()) {
      if (!exported.contains(packageOf(entry.getKey()))) {
        offenders.add(entry.getKey() + " <- " + entry.getValue());
      }
    }
    assertTrue(reachedFrom.size() >= 50, "only " + reachedFrom.size() + " spi closure types found");
    assertEquals(Set.of(), offenders, "spi closure reaching unexported engine types");
  }

  /**
   * The bound model keeps no parser syntax tree: an unbound lambda's parsed body is the opaque
   * {@code UnboundLambdaBody}, and only the shared vocabulary of {@code parser.model} is named.
   */
  @Test
  void theBoundModelNamesNoParserSyntaxTree() {
    Path classes = Path.of("..", "binder", "build", "classes", "java", "main");
    String parser = (PREFIX + "parser").replace('.', '/') + "/";
    String model = parser + "model/";
    Set<String> offenders = new TreeSet<>();
    int boundTypes = 0;
    for (ClassFileRef ref :
        DependencyScanner.classesOf(classes.resolve((PREFIX + "binder.bound").replace('.', '/')))) {
      boundTypes++;
      for (String target : ref.publicApiReferences()) {
        String element = DependencyScanner.arrayElementType(target);
        if (element != null && element.startsWith(parser) && !inPackage(element, model)) {
          offenders.add(ref.internalName() + " -> " + element);
        }
      }
    }
    assertTrue(boundTypes >= 10, "only " + boundTypes + " bound types found");
    assertEquals(Set.of(), offenders, "bound model signatures naming parser syntax types");
  }

  /** Every compiled main class of every project, by internal name. */
  private static Map<String, ClassFileRef> allClasses() throws IOException {
    Map<String, ClassFileRef> classes = new TreeMap<>();
    for (String project : projects()) {
      Path dir = Path.of("..", project, "build", "classes", "java", "main");
      for (ClassFileRef ref : DependencyScanner.classesOf(dir)) {
        classes.put(ref.internalName(), ref);
      }
    }
    return classes;
  }

  /**
   * The project types reachable from every public {@code spi} type (and, with {@code withApi}, from
   * every public {@code api} type) through supertypes, permitted subclasses, public nested types,
   * public or protected member signatures and declared exceptions, each with the type it was
   * reached from.
   */
  private static Map<String, String> closure(Map<String, ClassFileRef> classes, boolean withApi) {
    java.util.ArrayDeque<String> work = new java.util.ArrayDeque<>();
    Map<String, String> reachedFrom = new TreeMap<>();
    for (ClassFileRef ref : classes.values()) {
      if (!ref.publicType()) {
        continue;
      }
      String pkg = packageOf(ref.internalName());
      if (pkg.endsWith(".spi") || (withApi && pkg.equals(PREFIX + "api"))) {
        reachedFrom.put(ref.internalName(), "root");
        work.add(ref.internalName());
      }
    }
    while (!work.isEmpty()) {
      String name = work.poll();
      Set<String> targets = new TreeSet<>(classes.get(name).publicApiReferences());
      for (ClassFileRef nested : classes.values()) {
        if (nested.publicType() && nested.internalName().startsWith(name + "$")) {
          targets.add(nested.internalName());
        }
      }
      for (String target : targets) {
        String element = DependencyScanner.arrayElementType(target);
        if (element != null && classes.containsKey(element) && !reachedFrom.containsKey(element)) {
          reachedFrom.put(element, name);
          work.add(element);
        }
      }
    }
    return reachedFrom;
  }

  /**
   * Unqualified exports that are not model packages: the user API, the maintainer-owned contract
   * surface, and the entry points of the optional plugin modules, which are their own API.
   */
  private static final Set<String> NOT_MODEL_PACKAGES =
      Set.of(
          PREFIX + "api",
          PREFIX + "common.contract",
          PREFIX + "s3",
          PREFIX + "webhdfs",
          PREFIX + "arrow",
          PREFIX + "bolt");

  /**
   * Public engine helpers that stay in a model package although nothing public reaches them, each
   * with its reason. The list only shrinks: an entry that is reached or no longer public fails.
   */
  private static final Map<String, String> PINNED_MODEL_HELPERS =
      Map.of(
          "common.vector.DataChunkPool",
          "borrows chunks through the package-private pool guards and borrow shells of DataChunk,"
              + " DataChunkState and ValueVector",
          "common.vector.PooledBatch",
          "returns its slot through DataChunkPool's package-private slot type",
          "common.vector.NestedPublication",
          "publishes nested vectors through ValueVector's package-private publication buffers",
          "common.vector.ScratchBuffers",
          "allocates through the package-private VectorAllocators",
          "common.vector.SelectionCursor",
          "reads SelectionVector's package-private representation",
          "function.model.Utf8ConstantPool",
          "interns through Utf8Constant's package-private constructors",
          "common.memory.ArrowCData",
          "exports results through PublicationRetain's package-private export address");

  /**
   * Requirement "Plugin registration": every public top-level type of a model package (an
   * unqualified export other than {@code api} and the {@code spi} packages) is reached from a
   * public {@code spi} or {@code api} type, apart from the pinned helpers.
   */
  @Test
  void modelPackagesHoldOnlyTheReachedModel() throws IOException {
    Map<String, ClassFileRef> classes = allClasses();
    Map<String, String> reached = closure(classes, true);
    Set<String> models = new TreeSet<>();
    for (Set<String> packages : UNQUALIFIED_EXPORTS.values()) {
      for (String name : packages) {
        if (!name.endsWith(".spi") && !NOT_MODEL_PACKAGES.contains(name)) {
          models.add(name);
        }
      }
    }
    Set<String> unreached = new TreeSet<>();
    for (ClassFileRef ref : classes.values()) {
      String name = ref.internalName();
      if (ref.publicType()
          && !name.contains("$")
          && !name.endsWith("/package-info")
          && models.contains(packageOf(name))
          && !reached.containsKey(name)) {
        unreached.add(name.replace('/', '.').substring(PREFIX.length()));
      }
    }
    assertEquals(
        new TreeSet<>(PINNED_MODEL_HELPERS.keySet()),
        unreached,
        "unreached public types in model packages (left) versus the pinned helpers (right)");
  }

  /**
   * A consumer that requires one module must read every type that module's exported public
   * signatures name: each other project module, and each Arrow module, named there is {@code
   * requires transitive} (the build declares the same projects {@code api}, so the published
   * metadata puts them on the consumer's compile classpath).
   */
  @Test
  void modulesNamedInExportedSignaturesAreRequiredTransitively() throws IOException {
    Map<String, String> projectOfClass = new TreeMap<>();
    Map<String, List<ClassFileRef>> classesOfProject = new TreeMap<>();
    for (String project : projects()) {
      Path dir = Path.of("..", project, "build", "classes", "java", "main");
      List<ClassFileRef> refs = DependencyScanner.classesOf(dir);
      classesOfProject.put(project, refs);
      for (ClassFileRef ref : refs) {
        projectOfClass.put(ref.internalName(), project);
      }
    }
    Set<String> missing = new TreeSet<>();
    for (String project : projects()) {
      ModuleDescriptor module = descriptor(project);
      Set<String> exported = new TreeSet<>();
      for (ModuleDescriptor.Exports exports : module.exports()) {
        if (!exports.isQualified()) {
          exported.add(exports.source());
        }
      }
      Set<String> transitive = new TreeSet<>();
      for (ModuleDescriptor.Requires requires : module.requires()) {
        if (requires.modifiers().contains(ModuleDescriptor.Requires.Modifier.TRANSITIVE)) {
          transitive.add(requires.name());
        }
      }
      for (ClassFileRef ref : classesOfProject.get(project)) {
        if (!ref.publicType() || !exported.contains(packageOf(ref.internalName()))) {
          continue;
        }
        for (String target : ref.publicApiReferences()) {
          String element = DependencyScanner.arrayElementType(target);
          if (element == null) {
            continue;
          }
          String needed = requiredModule(element, projectOfClass);
          if (needed != null && !needed.equals(module.name()) && !transitive.contains(needed)) {
            missing.add(
                project
                    + " requires transitive "
                    + needed
                    + " ("
                    + ref.internalName()
                    + " -> "
                    + element
                    + ")");
          }
        }
      }
    }
    assertEquals(Set.of(), missing, "exported signatures naming modules a consumer cannot read");
  }

  /** The module a consumer must read for {@code internalName}, or null for the JDK. */
  private static String requiredModule(String internalName, Map<String, String> projectOfClass) {
    String project = projectOfClass.get(internalName);
    if (project != null) {
      return PREFIX + project;
    }
    for (var arrow :
        Map.of(
                "org/apache/arrow/c/", "org.apache.arrow.c",
                "org/apache/arrow/memory/", "org.apache.arrow.memory.core",
                "org/apache/arrow/vector/", "org.apache.arrow.vector")
            .entrySet()) {
      if (internalName.startsWith(arrow.getKey())) {
        return arrow.getValue();
      }
    }
    return null;
  }

  private static String packageOf(String internalName) {
    return internalName.substring(0, internalName.lastIndexOf('/')).replace('/', '.');
  }

  /** Whether {@code internalName} is a class of exactly the package {@code prefix} names. */
  private static boolean inPackage(String internalName, String prefix) {
    return internalName.startsWith(prefix) && internalName.indexOf('/', prefix.length()) < 0;
  }

  private static boolean isSpi(String internalName) {
    return internalName.startsWith(PREFIX.replace('.', '/')) && internalName.contains("/spi/");
  }

  private static List<String> projects() throws IOException {
    try (var dirs = Files.list(Path.of(".."))) {
      return dirs.filter(dir -> Files.isRegularFile(dir.resolve("src/main/java/module-info.java")))
          .map(dir -> dir.getFileName().toString())
          .sorted()
          .toList();
    }
  }

  private static ModuleDescriptor descriptor(String project) throws IOException {
    Path file = Path.of("..", project, "build", "classes", "java", "main", "module-info.class");
    assertTrue(Files.isRegularFile(file), "missing compiled module descriptor of :" + project);
    try (InputStream in = Files.newInputStream(file)) {
      return ModuleDescriptor.read(in);
    }
  }
}
