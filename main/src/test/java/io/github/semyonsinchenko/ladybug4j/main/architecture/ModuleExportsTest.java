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
          Map.entry("catalog", Set.of(PREFIX + "catalog")),
          Map.entry("processor", Set.of(PREFIX + "processor.spi")),
          Map.entry("storage", Set.of(PREFIX + "storage", PREFIX + "storage.spi")),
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
                  PREFIX + "common.contract",
                  PREFIX + "common.vector",
                  PREFIX + "common.memory")));

  /**
   * Packages the SPI closure still reaches although they are not exported, each with the reason.
   * The list only shrinks: a package that is no longer reached fails the test until it is removed.
   */
  private static final Map<String, String> KNOWN_CLOSURE_LEAKS =
      Map.of(
          "parser",
          "bound expressions keep the source span of their parsed expression",
          "parser.expression",
          "bound expressions reuse the parser's expression and subquery kinds and keep the parsed"
              + " lambda body",
          "parser.query",
          "bound match clauses and path semantics reuse the parser's pattern vocabulary",
          "common.compat",
          "value vectors expose internal IDs and copy reasons their stable codes",
          "common.compat.ser",
          "logical types convert to and from their serialized native form");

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
   * Every engine type reachable from a public {@code spi} type, through supertypes, permitted
   * subclasses, public nested types and public or protected member signatures and exceptions, lies
   * in an unqualified export, apart from the listed known leaks.
   */
  @Test
  void theSpiClosureStaysInsideTheUnqualifiedExports() throws IOException {
    Map<String, ClassFileRef> classes = new TreeMap<>();
    for (String project : projects()) {
      Path dir = Path.of("..", project, "build", "classes", "java", "main");
      for (ClassFileRef ref : DependencyScanner.classesOf(dir)) {
        classes.put(ref.internalName(), ref);
      }
    }
    Set<String> exported = new TreeSet<>();
    for (Set<String> packages : UNQUALIFIED_EXPORTS.values()) {
      exported.addAll(packages);
    }
    java.util.ArrayDeque<String> work = new java.util.ArrayDeque<>();
    Map<String, String> reachedFrom = new TreeMap<>();
    for (ClassFileRef ref : classes.values()) {
      if (ref.publicType() && packageOf(ref.internalName()).endsWith(".spi")) {
        reachedFrom.put(ref.internalName(), "spi");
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
    Set<String> offenders = new TreeSet<>();
    Set<String> leakedPackages = new TreeSet<>();
    for (var entry : reachedFrom.entrySet()) {
      String pkg = packageOf(entry.getKey());
      if (exported.contains(pkg)) {
        continue;
      }
      String relative = pkg.substring(PREFIX.length());
      leakedPackages.add(relative);
      if (!KNOWN_CLOSURE_LEAKS.containsKey(relative)) {
        offenders.add(entry.getKey() + " <- " + entry.getValue());
      }
    }
    assertTrue(reachedFrom.size() >= 50, "only " + reachedFrom.size() + " spi closure types found");
    assertEquals(Set.of(), offenders, "spi closure reaching unexported engine types");
    assertEquals(
        new TreeSet<>(KNOWN_CLOSURE_LEAKS.keySet()),
        leakedPackages,
        "known closure leaks out of date");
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
