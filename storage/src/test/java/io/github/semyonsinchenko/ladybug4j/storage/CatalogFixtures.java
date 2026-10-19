package io.github.semyonsinchenko.ladybug4j.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Builds mutated copies of the committed native-version-47 database fixtures. */
final class CatalogFixtures {

  private CatalogFixtures() {}

  /** The bytes of one committed fixture database. */
  static byte[] database(String name) {
    byte[] bytes = Fixtures.bytes("databases/" + name);
    return java.util.Arrays.copyOf(bytes, bytes.length);
  }

  /** Writes {@code bytes} into {@code tempDir} under {@code name} and returns the path. */
  static Path write(byte[] bytes, String name, Path tempDir) {
    Path target = tempDir.resolve(name);
    try {
      Files.write(target, bytes);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return target;
  }

  /** A copy of the fixture with one byte replaced. */
  static byte[] withByte(byte[] bytes, int offset, int value) {
    byte[] copy = java.util.Arrays.copyOf(bytes, bytes.length);
    copy[offset] = (byte) value;
    return copy;
  }
}
