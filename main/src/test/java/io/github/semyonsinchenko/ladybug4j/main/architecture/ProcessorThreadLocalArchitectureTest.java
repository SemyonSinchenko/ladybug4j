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
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * A streamed root worker parks and resumes on another scheduler thread, so its operator state must
 * live in worker-local objects: no compiled processor main class refers to {@code ThreadLocal} or
 * {@code InheritableThreadLocal}. Any reference, including a field or local type, names the class
 * in the constant pool.
 */
class ProcessorThreadLocalArchitectureTest {

  /** Fails an empty or partial scan of the processor main classes. */
  private static final int MIN_SCANNED_CLASSES = 100;

  private static final byte[] THREAD_LOCAL =
      "java/lang/ThreadLocal".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] INHERITABLE =
      "java/lang/InheritableThreadLocal".getBytes(StandardCharsets.US_ASCII);

  @Test
  void processorClassesUseNoThreadLocal() throws IOException {
    String property = System.getProperty("ladybug4j.scanClassDirs");
    assertNotNull(property, "ladybug4j.scanClassDirs is not set by main/build.gradle.kts");
    List<Path> processorDirs =
        Arrays.stream(property.split(File.pathSeparator))
            .map(Path::of)
            .filter(dir -> dir.getFileName().toString().equals("main"))
            .filter(dir -> dir.toString().contains(File.separator + "processor" + File.separator))
            .toList();
    List<String> hits = new ArrayList<>();
    int classes = 0;
    for (Path dir : processorDirs) {
      if (!Files.isDirectory(dir)) {
        continue;
      }
      try (Stream<Path> files = Files.walk(dir)) {
        for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
          classes++;
          byte[] bytes = Files.readAllBytes(file);
          if (contains(bytes, THREAD_LOCAL) || contains(bytes, INHERITABLE)) {
            hits.add(dir.relativize(file).toString());
          }
        }
      }
    }
    assertTrue(
        classes >= MIN_SCANNED_CLASSES,
        "scanned only " + classes + " processor classes, expected " + MIN_SCANNED_CLASSES);
    assertEquals(List.of(), hits, "processor classes referring to ThreadLocal");
  }

  @Test
  void theScanFindsAReference() {
    byte[] canary = "Ljava/lang/ThreadLocal;".getBytes(StandardCharsets.US_ASCII);
    assertTrue(contains(canary, THREAD_LOCAL));
    assertTrue(!contains("java/lang/Thread".getBytes(StandardCharsets.US_ASCII), THREAD_LOCAL));
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }
}
