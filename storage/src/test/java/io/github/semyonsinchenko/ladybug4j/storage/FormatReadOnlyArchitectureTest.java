package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The format layer stays read-only and raw-address free: positioned reads are the supported page
 * source, and no mapped, writable, or unsafe native-file API is reachable from format code. The one
 * FFM boundary, {@code NativeFile}, opens descriptors read-only and links no writing call.
 */
class FormatReadOnlyArchitectureTest {

  private static final List<String> FORMAT_SOURCES =
      List.of("PageRange.java", "PageFile.java", "DatabaseHeader.java", "FormatInspector.java");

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
        assertTrue(
            source.contains("bytes.open(location)"), name + " opens through its byte source");
        assertTrue(!source.contains("FileChannel"), name + " must not read through a FileChannel");
      }
    }
  }

  /** Open flags and linked libc symbols of the only descriptor-owning class. */
  @Test
  void nativeFileOpensReadOnlyAndLinksNoWritingCall() throws IOException {
    String source = find(Path.of("src", "main", "java"), "NativeFile.java");
    assertTrue(source.contains("O_RDONLY | O_CLOEXEC"), "NativeFile opens read-only");
    assertTrue(
        source.contains("setLock(F_RDLCK)") && source.contains("setLock(F_UNLCK)"),
        "NativeFile takes only shared record locks and releases them");
    for (String token :
        List.of(
            "O_WRONLY",
            "O_RDWR",
            "O_CREAT",
            "O_TRUNC",
            "O_APPEND",
            "\"write\"",
            "\"pwrite\"",
            "\"ftruncate\"",
            "\"unlink\"",
            "\"mmap\"",
            // Record locks are shared only (exclusive reads): never a write lock.
            "F_WRLCK",
            "F_SETLKW",
            "address()",
            "Unsafe")) {
      assertTrue(!source.contains(token), "NativeFile references forbidden API: " + token);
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
