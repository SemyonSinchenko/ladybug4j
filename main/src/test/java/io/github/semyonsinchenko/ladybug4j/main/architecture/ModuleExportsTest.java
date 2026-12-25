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
      Map.of(
          "main",
          Set.of(PREFIX + "api"),
          "optimizer",
          Set.of(PREFIX + "optimizer", PREFIX + "optimizer.spi"),
          "planner",
          Set.of(PREFIX + "planner"),
          "binder",
          Set.of(PREFIX + "binder", PREFIX + "binder.spi"),
          "catalog",
          Set.of(PREFIX + "catalog"),
          "processor",
          Set.of(PREFIX + "processor.spi"),
          "storage",
          Set.of(PREFIX + "storage", PREFIX + "storage.spi"),
          "function",
          Set.of(PREFIX + "function", PREFIX + "function.spi"),
          "common",
          Set.of(
              PREFIX + "common.types",
              PREFIX + "common.contract",
              PREFIX + "common.vector",
              PREFIX + "common.memory"));

  /** Non-JDK packages an SPI signature may name besides the unqualified exports. */
  private static final List<String> SPI_EXTERNAL_ALLOWED = List.of("java/", "org/apache/arrow/");

  /** Non-JDK packages a public API signature may name besides the API's own. */
  private static final List<String> API_EXTERNAL_ALLOWED =
      List.of("java/", "org/apache/arrow/memory/", "org/apache/arrow/vector/ipc/");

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
