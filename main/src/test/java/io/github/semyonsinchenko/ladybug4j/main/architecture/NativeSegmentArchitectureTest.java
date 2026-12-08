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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Change 124.9 "Native segments on hot paths": vector, selection, and stage views expose only
 * native segments, so a kernel call site never mixes heap and native segment classes. Heap segments
 * ({@code MemorySegment.ofArray}) appear in main sources only at the documented API boundaries
 * below, each with the reason it is not a hot-path view.
 */
class NativeSegmentArchitectureTest {

  private static final Pattern HEAP_SEGMENT =
      Pattern.compile("MemorySegment\\s*\\.\\s*ofArray\\s*\\(");
  private static final Pattern COMMENT = Pattern.compile("//[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL);

  /** Allowed heap-segment sites per source file, by path suffix, with the boundary they serve. */
  private static final Map<String, Integer> ALLOWED =
      Map.of(
          // appendUtf8(int, byte[]): the producer API for Java-held bytes, copied into the vector.
          "ladybug4j/common/vector/ValueVector.java", 1,
          // DateParser.parse(byte[]): plan-time parsing of a literal held as Java bytes.
          "ladybug4j/function/scalar/DateParser.java", 1,
          // TimestampText: plan-time parsing of a literal held as Java bytes.
          "ladybug4j/function/scalar/TimestampText.java", 1,
          // DatetimePattern.planText: plan-time folding of temporal text held as Java bytes.
          "ladybug4j/function/scalar/DatetimePattern.java", 1,
          // Utf8Constant: a plan constant; generated stages read worker-owned native copies.
          "ladybug4j/function/string/Utf8Constant.java", 1,
          // ValueAccess: a union type's member names, a per-evaluator plan constant.
          "ladybug4j/function/kernel/ValueAccess.java", 1,
          // VerifyingTopKStage: verification mode's interpreted re-encoding into worker heap
          // scratch, compared with the generated records and discarded (change 136).
          "ladybug4j/codegen/VerifyingTopKStage.java", 1,
          // PathPropertyProbe: per-query label constants copied into path results.
          "ladybug4j/processor/PathPropertyProbe.java", 1,
          // NativeFile: pread into a caller's Java array at the file I/O boundary.
          "ladybug4j/storage/NativeFile.java", 1);

  /** Fails an empty or partial scan. */
  private static final int MIN_SCANNED_SOURCES = 450;

  @Test
  void heapSegmentsAppearOnlyAtDocumentedBoundaries() throws IOException {
    String property = System.getProperty("ladybug4j.scanSourceRoots");
    assertNotNull(property, "ladybug4j.scanSourceRoots is not set by main/build.gradle.kts");
    Map<String, String> sources = new TreeMap<>();
    for (String root : property.split(File.pathSeparator)) {
      Path dir = Path.of(root);
      assertTrue(Files.isDirectory(dir), "missing source root: " + dir);
      try (Stream<Path> walk = Files.walk(dir)) {
        for (Path path : walk.filter(p -> p.toString().endsWith(".java")).toList()) {
          sources.put(path.toString(), Files.readString(path, StandardCharsets.UTF_8));
        }
      }
    }
    assertTrue(sources.size() >= MIN_SCANNED_SOURCES, "scanned only " + sources.size());
    assertEquals(List.of(), violations(sources));
  }

  @Test
  void gateFailsOnAPlantedHeapSegment() {
    String planted =
        """
        class VectorView {
          // MemorySegment.ofArray(new byte[0]) in a comment is fine
          static final Object EMPTY = MemorySegment.ofArray(new byte[0]);
        }
        """;
    assertEquals(
        List.of("ladybug4j/common/vector/VectorView.java: 1 heap segment site(s), allowed 0"),
        violations(Map.of("ladybug4j/common/vector/VectorView.java", planted)));
  }

  private static List<String> violations(Map<String, String> sources) {
    List<String> violations = new ArrayList<>();
    for (Map.Entry<String, String> source : sources.entrySet()) {
      String path = source.getKey().replace(File.separatorChar, '/');
      Matcher matcher = HEAP_SEGMENT.matcher(COMMENT.matcher(source.getValue()).replaceAll(""));
      int sites = 0;
      while (matcher.find()) {
        sites++;
      }
      int allowed = 0;
      for (Map.Entry<String, Integer> entry : ALLOWED.entrySet()) {
        if (path.endsWith(entry.getKey())) {
          allowed = entry.getValue();
        }
      }
      if (sites > allowed) {
        String shown = path.substring(Math.max(0, path.indexOf("ladybug4j/")));
        violations.add(shown + ": " + sites + " heap segment site(s), allowed " + allowed);
      }
    }
    return violations;
  }
}
