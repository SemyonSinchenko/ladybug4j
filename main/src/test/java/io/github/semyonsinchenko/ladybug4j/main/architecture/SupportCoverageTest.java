package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.main.LadybugSupportRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.lang.module.ModuleDescriptor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Requirement "Support status metadata": every public contract, a public top-level type of an
 * unqualified-exported package, has exactly one support entry in the complete registry, under the
 * area of its module ({@code api} for the user API). Entries for internal types and entries that
 * name a capability rather than a type are capability claims; they are allowed but not required.
 */
class SupportCoverageTest {

  private static final String PREFIX = "io.github.semyonsinchenko.ladybug4j.";

  /** Fails an empty or partial scan. */
  private static final int MIN_PUBLIC_CONTRACTS = 150;

  @Test
  void everyExportedPublicTypeHasExactlyOneSupportEntry() throws IOException {
    List<SupportEntry> entries = LadybugSupportRegistry.build().entries();
    Set<String> keys = new HashSet<>();
    Set<String> duplicates = new TreeSet<>();
    for (SupportEntry entry : entries) {
      if (!keys.add(entry.area() + "." + entry.contract())) {
        duplicates.add(entry.area() + "." + entry.contract());
      }
    }
    assertEquals(Set.of(), duplicates, "contracts registered more than once");

    Set<String> missing = new TreeSet<>();
    int contracts = 0;
    for (String project : projects()) {
      Path classes = Path.of("..", project, "build", "classes", "java", "main");
      for (ModuleDescriptor.Exports exports : descriptor(classes).exports()) {
        if (exports.isQualified()) {
          continue;
        }
        String area = exports.source().equals(PREFIX + "api") ? "api" : project;
        for (String name : publicTopLevelTypes(classes, exports.source())) {
          if (name.endsWith("Contracts")) {
            continue; // the module's support catalog itself
          }
          contracts++;
          if (!keys.contains(area + "." + name)) {
            missing.add(area + "." + name + " (" + exports.source() + ")");
          }
        }
      }
    }
    assertTrue(contracts >= MIN_PUBLIC_CONTRACTS, "scanned only " + contracts + " contracts");
    assertEquals(Set.of(), missing, "exported public types without a support entry");
  }

  private static Set<String> publicTopLevelTypes(Path classes, String packageName)
      throws IOException {
    Set<String> names = new TreeSet<>();
    Path dir = classes.resolve(packageName.replace('.', '/'));
    try (var files = Files.list(dir)) {
      for (Path file : files.toList()) {
        String fileName = file.getFileName().toString();
        if (!fileName.endsWith(".class")
            || fileName.contains("$")
            || fileName.equals("package-info.class")) {
          continue;
        }
        var model = java.lang.classfile.ClassFile.of().parse(file);
        if (model.flags().has(java.lang.reflect.AccessFlag.PUBLIC)) {
          names.add(fileName.substring(0, fileName.length() - ".class".length()));
        }
      }
    }
    return names;
  }

  private static List<String> projects() throws IOException {
    try (var dirs = Files.list(Path.of(".."))) {
      return dirs.filter(dir -> Files.isRegularFile(dir.resolve("src/main/java/module-info.java")))
          .map(dir -> dir.getFileName().toString())
          .sorted()
          .toList();
    }
  }

  private static ModuleDescriptor descriptor(Path classes) throws IOException {
    Path file = classes.resolve("module-info.class");
    assertTrue(Files.isRegularFile(file), "missing compiled module descriptor in " + classes);
    try (InputStream in = Files.newInputStream(file)) {
      return ModuleDescriptor.read(in);
    }
  }
}
