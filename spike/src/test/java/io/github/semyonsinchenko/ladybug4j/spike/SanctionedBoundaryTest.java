package io.github.semyonsinchenko.ladybug4j.spike;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Enforces the sanctioned memory boundary: address extraction and raw-address segment construction
 * may appear only inside the adapter. Kernels, generated code, and everything else must go through
 * bounded views.
 */
class SanctionedBoundaryTest {

  private static final Path MAIN_SOURCES = Path.of("src/main/java");

  private static final List<String> FORBIDDEN =
      List.of(
          "MemorySegment.ofAddress",
          "memoryAddress()",
          "PlatformDependent",
          "sun.misc.Unsafe",
          "TheUnsafe");

  @Test
  void forbiddenApisAppearOnlyInTheSanctionedAdapter() throws IOException {
    assertTrue(Files.isDirectory(MAIN_SOURCES), "run from the module directory");
    try (Stream<Path> sources = Files.walk(MAIN_SOURCES)) {
      List<String> violations =
          sources
              .filter(p -> p.toString().endsWith(".java"))
              .filter(p -> !p.getFileName().toString().equals("ArrowSegmentAdapter.java"))
              .flatMap(
                  p -> {
                    try {
                      return checkFile(p).stream();
                    } catch (IOException e) {
                      throw new RuntimeException(e);
                    }
                  })
              .toList();
      assertTrue(
          violations.isEmpty(),
          () -> "forbidden memory APIs outside the adapter:\n" + String.join("\n", violations));
    }
  }

  private List<String> checkFile(Path file) throws IOException {
    List<String> lines = Files.readAllLines(file);
    List<String> found = new java.util.ArrayList<>();
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i);
      // Mentioning the rule in a comment is fine; using it is not. Strip comments.
      String code = line.replaceAll("//.*$", "");
      for (String token : FORBIDDEN) {
        if (code.contains(token)) {
          found.add(file + ":" + (i + 1) + " " + token);
        }
      }
    }
    return found;
  }
}
