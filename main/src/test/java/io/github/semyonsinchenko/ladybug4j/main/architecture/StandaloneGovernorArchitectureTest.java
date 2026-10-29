package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * No main-code governor has a private, independent budget: production governors are children of the
 * database {@code MemoryManager}. The standalone constructor stays for tests and benchmarks. The
 * allowlist names only {@code MemoryGovernor} itself, whose child factory calls its private
 * constructor; open-time page reads go through the database's shared page cache.
 */
class StandaloneGovernorArchitectureTest {

  private static final Pattern CONSTRUCTION =
      Pattern.compile("new\\s+[\\w.]*\\bMemoryGovernor\\s*\\(");
  private static final Pattern COMMENT = Pattern.compile("//[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL);

  /** Allowed construction sites per source file, by package path suffix. */
  private static final Map<String, Integer> ALLOWED =
      Map.of("ladybug4j/common/memory/MemoryGovernor.java", 1);

  /** Fails an empty or partial scan. */
  private static final int MIN_SCANNED_SOURCES = 450;

  @Test
  void mainSourcesCreateNoStandaloneGovernor() throws IOException {
    String property = System.getProperty("ladybug4j.scanSourceRoots");
    assertNotNull(property, "ladybug4j.scanSourceRoots is not set by main/build.gradle.kts");
    Map<String, String> sources = new TreeMap<>();
    for (String root : property.split(File.pathSeparator)) {
      Path dir = Path.of(root);
      assertTrue(Files.isDirectory(dir), "missing source root: " + dir);
      try (Stream<Path> walk = Files.walk(dir)) {
        for (Path path : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
          sources.put(path.toString(), Files.readString(path, StandardCharsets.UTF_8));
        }
      }
    }
    assertTrue(sources.size() >= MIN_SCANNED_SOURCES, "scanned only " + sources.size());
    assertEquals(List.of(), violations(sources));
  }

  @Test
  void gateFailsOnAPlantedExtraSite() {
    String planted =
        """
        class Planted {
          // new MemoryGovernor(1, metrics) in a comment is fine
          Object governor() {
            return new io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor(1, null);
          }
        }
        """;
    String pageFrames = "class PageFrames { Object g = new MemoryGovernor(1, null); }";
    String pagePins = "class PagePins { Object g = new MemoryGovernor (2, null); }";
    String twoInGovernor =
        "class MemoryGovernor { Object g = new MemoryGovernor(1, null);"
            + " Object h = new MemoryGovernor (2, null); }";
    assertEquals(
        List.of("main/Planted.java: 1 standalone governor construction(s), allowed 0"),
        violations(Map.of("main/Planted.java", planted)));
    assertEquals(
        List.of(
            "ladybug4j/storage/PageFrames.java: 1 standalone governor construction(s), allowed 0"),
        violations(Map.of("ladybug4j/storage/PageFrames.java", pageFrames)));
    assertEquals(
        List.of(
            "ladybug4j/storage/PagePins.java: 1 standalone governor construction(s), allowed 0"),
        violations(Map.of("ladybug4j/storage/PagePins.java", pagePins)));
    assertEquals(
        List.of(
            "ladybug4j/common/memory/MemoryGovernor.java: 2 standalone governor construction(s),"
                + " allowed 1"),
        violations(Map.of("ladybug4j/common/memory/MemoryGovernor.java", twoInGovernor)));
  }

  private static List<String> violations(Map<String, String> sources) {
    List<String> violations = new ArrayList<>();
    for (Map.Entry<String, String> source : new TreeMap<>(sources).entrySet()) {
      String code = COMMENT.matcher(source.getValue()).replaceAll("");
      Matcher matcher = CONSTRUCTION.matcher(code);
      int count = 0;
      while (matcher.find()) {
        count++;
      }
      int allowed = 0;
      for (Map.Entry<String, Integer> site : ALLOWED.entrySet()) {
        if (source.getKey().replace(File.separatorChar, '/').endsWith(site.getKey())) {
          allowed = site.getValue();
        }
      }
      if (count > allowed) {
        violations.add(
            source.getKey()
                + ": "
                + count
                + " standalone governor construction(s), allowed "
                + allowed);
      }
    }
    return violations;
  }
}
