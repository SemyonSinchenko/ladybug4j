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
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The execution vector capacity is an execution parameter (change 135.23): main code reads it from
 * {@code ExecutionOptions.vectorCapacity()} or from the capacity of the chunk it was handed, never
 * from the contract constant {@code Limits.DEFAULT_VECTOR_CAPACITY}. Only the options default may
 * read the constant, plus the allowlisted files below. The constant is a compile-time constant that
 * javac inlines, so no class file names it; the gate scans the hand-written main sources of every
 * subproject (the roots come from {@code main/build.gradle.kts} through {@code
 * ladybug4j.scanSourceRoots}), with comments removed.
 */
class VectorCapacityArchitectureTest {

  /**
   * Fails an empty or partial scan; the tree had about 900 main sources when the gate was added.
   */
  private static final int MIN_SCANNED_SOURCES = 600;

  /** The files that may read the constant, by path suffix, with the reason. */
  private static final Map<String, String> ALLOWED =
      Map.of(
          "common/contract/Limits.java",
          "defines the constant",
          "processor/ExecutionOptions.java",
          "the default of the execution parameter",
          "storage/StorageContracts.java",
          "the native release geometry text (format/native-v49), a fact of the native build");

  /** A qualified read, a static import of the constant, or a static wildcard import of Limits. */
  private static final Pattern READ =
      Pattern.compile(
          "\\bLimits\\s*\\.\\s*DEFAULT_VECTOR_CAPACITY\\b"
              + "|import\\s+static\\s+[\\w.]*\\bLimits\\s*\\.\\s*(DEFAULT_VECTOR_CAPACITY|\\*)");

  @Test
  void mainSourcesReadTheCapacityFromTheExecutionOptions() throws IOException {
    String property = System.getProperty("ladybug4j.scanSourceRoots");
    assertNotNull(property, "ladybug4j.scanSourceRoots is not set by main/build.gradle.kts");
    List<String> hits = new ArrayList<>();
    List<String> allowedSeen = new ArrayList<>();
    int sources = 0;
    for (String root : property.split(File.pathSeparator)) {
      Path dir = Path.of(root);
      assertTrue(Files.isDirectory(dir), "missing source root: " + dir);
      try (Stream<Path> walk = Files.walk(dir)) {
        for (Path file : walk.filter(path -> path.toString().endsWith(".java")).sorted().toList()) {
          sources++;
          String code = withoutComments(Files.readString(file, StandardCharsets.UTF_8));
          if (!READ.matcher(code).find()) {
            continue;
          }
          String path = file.toString().replace(File.separatorChar, '/');
          String allowed =
              ALLOWED.keySet().stream().filter(path::endsWith).findFirst().orElse(null);
          if (allowed == null) {
            hits.add(dir.relativize(file).toString());
          } else {
            allowedSeen.add(allowed);
          }
        }
      }
    }
    assertTrue(
        sources >= MIN_SCANNED_SOURCES,
        "scanned only " + sources + " main sources, expected " + MIN_SCANNED_SOURCES);
    assertEquals(
        List.of(),
        hits,
        "main sources reading Limits.DEFAULT_VECTOR_CAPACITY instead of the execution options");
    assertTrue(
        allowedSeen.contains("processor/ExecutionOptions.java"),
        "the options default no longer reads the constant: " + allowedSeen);
  }

  @Test
  void theScanFindsReadsAndIgnoresComments() {
    assertTrue(READ.matcher("int c = Limits.DEFAULT_VECTOR_CAPACITY;").find());
    assertTrue(READ.matcher("int c = Limits\n    .DEFAULT_VECTOR_CAPACITY;").find());
    assertTrue(READ.matcher("import static a.b.contract.Limits.DEFAULT_VECTOR_CAPACITY;").find());
    assertTrue(READ.matcher("import static a.b.contract.Limits.*;").find());
    assertTrue(!READ.matcher("int c = Limits.MAX_VECTOR_CAPACITY;").find());
    assertTrue(!READ.matcher("int c = ExecutionOptions.DEFAULT_VECTOR_CAPACITY;").find());
    String commented =
        withoutComments(
            "/** {@link Limits#DEFAULT_VECTOR_CAPACITY} and Limits.DEFAULT_VECTOR_CAPACITY */\n"
                + "int a; // Limits.DEFAULT_VECTOR_CAPACITY\n");
    assertTrue(!READ.matcher(commented).find(), commented);
  }

  /** {@code source} with block and line comments blanked; string literals are kept. */
  static String withoutComments(String source) {
    StringBuilder out = new StringBuilder(source.length());
    int i = 0;
    int n = source.length();
    while (i < n) {
      char c = source.charAt(i);
      if (c == '"' || c == '\'') {
        int end = i + 1;
        while (end < n && source.charAt(end) != c) {
          end += source.charAt(end) == '\\' ? 2 : 1;
        }
        end = Math.min(n, end + 1);
        out.append(source, i, end);
        i = end;
      } else if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
        while (i < n && source.charAt(i) != '\n') {
          i++;
        }
      } else if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
        int end = source.indexOf("*/", i + 2);
        i = end < 0 ? n : end + 2;
        out.append(' ');
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }
}
