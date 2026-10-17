package io.github.semyonsinchenko.ladybug4j.spike;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Stage-01 acceptance, redirected by stage 05: the production source trees of the runtime modules
 * must keep address extraction and raw-address segment construction inside {@code common}'s single
 * audited internal package. Kernels, generated code, and everything else must go through bounded
 * views.
 */
class SanctionedBoundaryTest {

  private static final List<String> SCANNED_MODULES =
      List.of(
          "binder",
          "catalog",
          "codegen",
          "common",
          "expression",
          "function",
          "graph",
          "main",
          "optimizer",
          "parser",
          "planner",
          "processor",
          "spike",
          "storage",
          "tools",
          "transaction");

  private static final String ADAPTER = "common/memory/internal/ArrowSegments.java";

  private static final List<String> FORBIDDEN =
      List.of(
          "MemorySegment.ofAddress",
          "memoryAddress()",
          "PlatformDependent",
          "sun.misc.Unsafe",
          "TheUnsafe");

  @Test
  void forbiddenApisAppearOnlyInTheSanctionedAdapter() throws IOException {
    Path commonSources = sourceRootOf("common");
    assertTrue(Files.isDirectory(commonSources), "run from the module directory");
    List<String> violations = new java.util.ArrayList<>();
    for (String module : SCANNED_MODULES) {
      Path sourceRoot = sourceRootOf(module);
      if (!Files.isDirectory(sourceRoot)) {
        continue;
      }
      try (Stream<Path> sources = Files.walk(sourceRoot)) {
        sources
            .filter(p -> p.toString().endsWith(".java"))
            .filter(p -> !p.toString().contains(ADAPTER))
            .flatMap(
                p -> {
                  try {
                    return checkFile(p).stream();
                  } catch (IOException e) {
                    throw new RuntimeException(e);
                  }
                })
            .forEach(violations::add);
      }
    }
    assertTrue(
        violations.isEmpty(),
        () ->
            "forbidden memory APIs outside the sanctioned adapter:\n"
                + String.join("\n", violations));
  }

  private static Path sourceRootOf(String module) {
    return module.equals("spike")
        ? Path.of("src", "main", "java")
        : Path.of("..", module, "src", "main", "java");
  }

  private List<String> checkFile(Path file) throws IOException {
    // Mentioning the rule in a comment is fine; using it is not. Strip block comments and line
    // comments before scanning. String literals containing a token are not lexed separately; a
    // token inside one is reported and must be reworded, which keeps the scan over-cautious
    // rather than silent.
    String text = Files.readString(file).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//.*$", "");
    List<String> found = new java.util.ArrayList<>();
    String[] lines = text.split("\n", -1);
    for (int i = 0; i < lines.length; i++) {
      for (String token : FORBIDDEN) {
        if (lines[i].contains(token)) {
          found.add(file + ":" + (i + 1) + " " + token);
        }
      }
    }
    return found;
  }
}
