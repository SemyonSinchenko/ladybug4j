package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.LadybugSupportRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Coverage check of the architecture map test data (main/src/test/resources/architecture): every
 * Gradle project is classified, every support-registry diagnostic identifier has exactly one map
 * row, and the JVM-specific areas are documented.
 */
class ArchitectureMapTest {

  private static String map() throws IOException {
    return Files.readString(Path.of("src/test/resources/architecture/architecture-map.md"));
  }

  private static int count(String haystack, String needle) {
    int count = 0;
    int index = 0;
    while ((index = haystack.indexOf(needle, index)) != -1) {
      count++;
      index += needle.length();
    }
    return count;
  }

  @Test
  void everyGradleProjectIsClassified() throws IOException {
    String map = map();
    String settings = Files.readString(Path.of("../settings.gradle.kts"));
    Matcher include = Pattern.compile("include\\(\"([a-z-]+)\"\\)").matcher(settings);
    while (include.find()) {
      String project = include.group(1);
      assertEquals(
          1,
          count(map, "| `:" + project + "` |"),
          "project not classified exactly once: " + project);
    }
    assertTrue(map.contains("| `build-logic` |"), "included build must be classified");
  }

  @Test
  void everySupportRegistryContractHasExactlyOneMapRow() throws IOException {
    String map = map();
    var registry = LadybugSupportRegistry.build();
    assertTrue(registry.size() >= 50, "stage-02 inventory should cover every runtime module");
    for (var entry : registry.entries()) {
      assertEquals(
          1,
          count(map, "| `" + entry.diagnosticId() + "` |"),
          "contract must have exactly one map table row: " + entry.diagnosticId());
    }
  }

  @Test
  void everyContractAreaMapsImplementationAndHeaderRoots() throws IOException {
    String map = map();
    String roots =
        map.substring(
            map.indexOf("| Contract area |"),
            map.indexOf("| Diagnostic ID |", map.indexOf("| Contract area |")));
    var registry = LadybugSupportRegistry.build();
    for (String area : registry.areas()) {
      Matcher row =
          Pattern.compile("(?m)^\\| `" + Pattern.quote(area) + "` \\| ([^|]+) \\| ([^|]+) \\|$")
              .matcher(roots);
      assertTrue(row.find(), "missing implementation/header root row for " + area);
      assertTrue(
          row.group(1).contains("src/")
              || row.group(1).contains("JVM-specific")
              || row.group(1).contains("repository-root"),
          "implementation root is not explicit for " + area);
      assertTrue(
          row.group(2).contains("src/include/")
              || row.group(2).contains("no native")
              || row.group(2).contains("JVM-specific"),
          "header root is not explicit for " + area);
      assertTrue(!row.find(), "duplicate implementation/header root row for " + area);
    }
  }

  @Test
  void jvmSpecificAreasAreDocumented() throws IOException {
    String map = map();
    assertTrue(map.contains("`expression_evaluator` -> `expression`"));
    assertTrue(map.contains("`c_api`"));
    assertTrue(map.contains("`extension`"));
    assertTrue(map.contains("`antlr4`"));
    assertTrue(map.contains("`include` is a source-layout header container"));
  }
}
