package io.github.semyonsinchenko.ladybug4j.tools;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Locates the committed native-version-49 fixture tree from a tools test working dir. */
final class Fixtures {

  static final Path ROOT = locateRepoRoot().resolve("fixtures/native-v49");

  private Fixtures() {}

  static Path path(String relativePath) {
    return ROOT.resolve(relativePath);
  }

  static byte[] bytes(String relativePath) {
    try {
      return Files.readAllBytes(path(relativePath));
    } catch (IOException e) {
      throw new UncheckedIOException("fixture missing: " + relativePath, e);
    }
  }

  static Path copy(String relativePath, Path tempDir) {
    Path target = tempDir.resolve(Path.of(relativePath).getFileName().toString());
    try {
      Files.write(target, bytes(relativePath));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return target;
  }

  private static Path locateRepoRoot() {
    Path cwd = Paths.get("").toAbsolutePath();
    for (Path dir = cwd; dir != null; dir = dir.getParent()) {
      if (Files.exists(dir.resolve("settings.gradle.kts"))) {
        return dir;
      }
    }
    throw new IllegalStateException("cannot locate the repository root from " + cwd);
  }
}
