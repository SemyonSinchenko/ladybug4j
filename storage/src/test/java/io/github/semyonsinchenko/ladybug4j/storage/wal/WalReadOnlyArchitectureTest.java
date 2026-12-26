package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The WAL layer stays read-only and raw-address free: positioned reads are the only file access,
 * and no mapped, writable, or unsafe native-file API is reachable from WAL code.
 */
class WalReadOnlyArchitectureTest {

  private static final List<String> WAL_SOURCES =
      List.of(
          "WalChecksum.java",
          "WalInput.java",
          "WalHeader.java",
          "WalFrame.java",
          "WalRecordType.java",
          "WalRecord.java",
          "SerializedValueVector.java",
          "WalPayloadDecoder.java",
          "WalReplayPlan.java",
          "WalReplayer.java",
          "WalInspector.java");

  private static final List<String> FORBIDDEN =
      List.of(
          "MemorySegment",
          "Unsafe",
          "RandomAccessFile",
          "MappedByteBuffer",
          "MapMode",
          "StandardOpenOption.WRITE",
          "StandardOpenOption.APPEND",
          "StandardOpenOption.TRUNCATE_EXISTING",
          "StandardOpenOption.DELETE_ON_CLOSE",
          "Files.write(",
          "Files.delete",
          "Files.move",
          "address()");

  @Test
  void walCodeExposesNoRawAddressOrWritableNativeApi() throws IOException {
    Path sourceRoot = Path.of("src", "main", "java");
    assertTrue(Files.isDirectory(sourceRoot), "test runs from the storage module directory");
    for (String name : WAL_SOURCES) {
      String source = find(sourceRoot, name);
      for (String token : FORBIDDEN) {
        assertTrue(!source.contains(token), name + " references forbidden API: " + token);
      }
    }
    String input = find(sourceRoot, "WalInput.java");
    assertTrue(
        input.contains("bytes.open(location)"),
        "WalInput opens through the read-only byte source of its location");
    assertTrue(!input.contains("FileChannel"), "WalInput must not read through a FileChannel");
  }

  private static String find(Path root, String name) throws IOException {
    try (var stream = Files.walk(root)) {
      Path file =
          stream
              .filter(p -> p.getFileName().toString().equals(name))
              .findFirst()
              .orElseThrow(() -> new AssertionError("WAL source missing: " + name));
      return Files.readString(file);
    }
  }
}
