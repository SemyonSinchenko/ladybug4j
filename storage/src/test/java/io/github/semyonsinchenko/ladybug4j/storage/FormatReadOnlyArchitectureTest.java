package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The format layer stays read-only and raw-address free: positioned reads are the supported page
 * source, and no mapped, writable, or unsafe native-file API is reachable from format code.
 */
class FormatReadOnlyArchitectureTest {

  private static final List<String> FORMAT_SOURCES =
      List.of(
          "SystemConfig.java",
          "PageRange.java",
          "PageFile.java",
          "DatabaseHeader.java",
          "FormatInspector.java");

  private static final List<String> FORBIDDEN =
      List.of(
          "MemorySegment",
          "Unsafe",
          "RandomAccessFile",
          "MappedByteBuffer",
          "MapMode",
          "WRITE",
          "APPEND",
          "TRUNCATE_EXISTING",
          "DELETE_ON_CLOSE",
          "jni",
          "address()");

  @Test
  void formatCodeExposesNoRawAddressOrWritableNativeApi() throws IOException {
    Path sourceRoot = Path.of("src", "main", "java");
    assertTrue(Files.isDirectory(sourceRoot), "test runs from the storage module directory");
    for (String name : FORMAT_SOURCES) {
      String source = find(sourceRoot, name);
      for (String token : FORBIDDEN) {
        assertTrue(!source.contains(token), name + " references forbidden API: " + token);
      }
      if (name.equals("PageFile.java")) {
        assertTrue(source.contains("StandardOpenOption.READ"), name + " opens read-only");
      }
    }
  }

  private static String find(Path root, String name) throws IOException {
    try (var stream = Files.walk(root)) {
      Path file =
          stream
              .filter(p -> p.getFileName().toString().equals(name))
              .findFirst()
              .orElseThrow(() -> new AssertionError("format source missing: " + name));
      return Files.readString(file);
    }
  }
}
