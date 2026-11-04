package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The interpreter contains no hand-written per-operation batch loop: every {@link Kernel}
 * implementation is a build output, and no generated kernel source or extracted body is ever
 * committed under {@code src/}.
 */
class InterpreterKernelSourceTest {

  private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();

  @Test
  void noMainSourceImplementsKernel() throws IOException {
    Path main = ROOT.resolve("expression/src/main/java");
    assertTrue(Files.isDirectory(main), main.toString());
    int scanned = 0;
    try (Stream<Path> walk = Files.walk(main)) {
      for (Path source : walk.filter(path -> path.toString().endsWith(".java")).toList()) {
        scanned++;
        String text = Files.readString(source, StandardCharsets.UTF_8);
        if (source.getFileName().toString().equals("Kernel.java")) {
          assertTrue(text.contains("interface Kernel"), source.toString());
          continue;
        }
        assertFalse(text.contains("implements Kernel"), source + " is a hand-written batch kernel");
      }
    }
    assertTrue(scanned > 10, "only " + scanned + " main sources scanned");
  }

  @Test
  void noGeneratedKernelOrBodyIsCommittedUnderSourceDirectories() throws IOException {
    try (Stream<Path> projects = Files.list(ROOT)) {
      List<Path> sources =
          projects
              .filter(Files::isDirectory)
              .map(project -> project.resolve("src"))
              .filter(Files::isDirectory)
              .toList();
      int scanned = 0;
      for (Path sourceRoot : sources) {
        try (Stream<Path> walk = Files.walk(sourceRoot)) {
          for (Path source : walk.filter(path -> path.toString().endsWith(".java")).toList()) {
            scanned++;
            String name = source.getFileName().toString();
            if (name.equals("Kernel.java")) {
              continue;
            }
            assertFalse(
                name.endsWith("Kernel.java"), "generated kernel source is committed: " + source);
            assertFalse(
                name.equals("KernelBodies.java"), "extracted bodies are committed: " + source);
          }
        }
      }
      assertTrue(scanned > 100, "only " + scanned + " sources scanned");
    }
  }
}
