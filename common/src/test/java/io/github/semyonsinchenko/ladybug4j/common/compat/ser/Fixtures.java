package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Locates the committed native-version-49 fixture tree from any module's test working dir. */
final class Fixtures {

  static final Path ROOT = locateRepoRoot().resolve("fixtures/native-v49");

  private Fixtures() {}

  static Path path(String relativePath) {
    return ROOT.resolve(relativePath);
  }

  static byte[] bytes(String relativePath) {
    try {
      return Files.readAllBytes(path(relativePath));
    } catch (java.io.IOException e) {
      throw new UncheckedIOException("fixture missing: " + relativePath, e);
    }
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
