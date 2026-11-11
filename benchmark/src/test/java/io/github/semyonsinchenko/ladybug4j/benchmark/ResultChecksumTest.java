package io.github.semyonsinchenko.ladybug4j.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.client.ArrowExport;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.junit.jupiter.api.Test;

/**
 * The result checksums of design D6 of change 102 against the committed test vectors, whose
 * expected values come from an independent implementation; batch splits and row order. The file
 * also holds vectors of types only native results carry yet (design D6 of change 103); a vector
 * runs here once all of its types are exportable.
 */
class ResultChecksumTest {

  /** One committed test vector. */
  record Vector(
      String name,
      List<String> types,
      List<List<Object>> rows,
      String checksum,
      String unorderedChecksum) {}

  @SuppressWarnings("unchecked")
  static List<Vector> vectors() throws IOException {
    try (InputStream in = ResultChecksumTest.class.getResourceAsStream("checksum-vectors.json")) {
      Map<String, Object> document =
          (Map<String, Object>)
              MiniJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
      assertEquals("ladybug4j.checksum-vectors/1", document.get("schema"));
      List<Vector> vectors = new ArrayList<>();
      for (Object entry : (List<Object>) document.get("vectors")) {
        Map<String, Object> vector = (Map<String, Object>) entry;
        vectors.add(
            new Vector(
                (String) vector.get("name"),
                (List<String>) vector.get("types"),
                (List<List<Object>>) vector.get("rows"),
                (String) vector.get("checksum"),
                (String) vector.get("unorderedChecksum")));
      }
      return vectors;
    }
  }

  /** The logical type of a vector column type such as {@code DECIMAL(18,2)}. */
  private static String baseType(String type) {
    int parenthesis = type.indexOf('(');
    return parenthesis < 0 ? type : type.substring(0, parenthesis);
  }

  private static boolean exportable(String type) {
    return ArrowExport.mapping(LogicalTypeId.valueOf(baseType(type))) != null;
  }

  /** The vectors whose types Ladybug4j exports; every other vector is native-only for now. */
  static List<Vector> exportableVectors() throws IOException {
    List<Vector> vectors = new ArrayList<>();
    for (Vector vector : vectors()) {
      if (vector.types().stream().allMatch(ResultChecksumTest::exportable)) {
        vectors.add(vector);
      }
    }
    return vectors;
  }

  /** The checksum of {@code rows} added in batches of at most {@code batchRows} rows. */
  private static ResultChecksum checksum(
      BufferAllocator allocator, List<String> types, List<List<Object>> rows, int batchRows) {
    ResultChecksum checksum = new ResultChecksum();
    boolean[] decimals = new boolean[types.size()];
    for (int c = 0; c < decimals.length; c++) {
      decimals[c] = baseType(types.get(c)).equals("DECIMAL");
    }
    checksum.reset(decimals);
    for (int from = 0; from < Math.max(rows.size(), 1); from += batchRows) {
      int to = Math.min(rows.size(), from + batchRows);
      try (VectorSchemaRoot root = ArrowBatches.batch(allocator, types, rows, from, to)) {
        checksum.add(root);
      }
    }
    return checksum;
  }

  @Test
  void theVectorsCoverEveryExportableTypeAndNulls() throws IOException {
    Set<String> covered = new HashSet<>();
    Set<String> withNull = new HashSet<>();
    for (Vector vector : exportableVectors()) {
      for (int c = 0; c < vector.types().size(); c++) {
        covered.add(baseType(vector.types().get(c)));
        for (List<Object> row : vector.rows()) {
          if (row.get(c) == null) {
            withNull.add(baseType(vector.types().get(c)));
          }
        }
      }
    }
    Set<String> exportable = new HashSet<>();
    for (LogicalTypeId type : LogicalTypeId.values()) {
      if (ArrowExport.mapping(type) != null) {
        exportable.add(type.name());
      }
    }
    assertEquals(exportable, covered);
    assertEquals(exportable, withNull);
  }

  @Test
  void theVectorsHoldTheNativeOnlyTypesWithNulls() throws IOException {
    Set<String> withNull = new HashSet<>();
    Set<String> decimalScales = new HashSet<>();
    for (Vector vector : vectors()) {
      for (int c = 0; c < vector.types().size(); c++) {
        String type = vector.types().get(c);
        if (baseType(type).equals("DECIMAL")) {
          decimalScales.add(type.substring(type.indexOf(',') + 1, type.length() - 1));
        }
        for (List<Object> row : vector.rows()) {
          if (row.get(c) == null) {
            withNull.add(baseType(type));
          }
        }
      }
    }
    assertTrue(
        withNull.containsAll(Set.of("TIMESTAMP", "DECIMAL", "INTERVAL")), withNull::toString);
    assertTrue(decimalScales.size() >= 2, decimalScales::toString);
  }

  @Test
  void bothChecksumsMatchTheCommittedVectors() throws IOException {
    try (BufferAllocator allocator = new RootAllocator()) {
      for (Vector vector : exportableVectors()) {
        ResultChecksum checksum = checksum(allocator, vector.types(), vector.rows(), 1 << 20);
        assertEquals(vector.rows().size(), checksum.rows(), vector.name());
        assertEquals(vector.checksum(), ResultChecksum.hex(checksum.ordered()), vector.name());
        assertEquals(
            vector.unorderedChecksum(), ResultChecksum.hex(checksum.unordered()), vector.name());
      }
    }
  }

  @Test
  void batchBoundariesDoNotMatter() throws IOException {
    try (BufferAllocator allocator = new RootAllocator()) {
      for (Vector vector : exportableVectors()) {
        ResultChecksum whole = checksum(allocator, vector.types(), vector.rows(), 1 << 20);
        for (int batchRows = 1; batchRows <= 3; batchRows++) {
          ResultChecksum split = checksum(allocator, vector.types(), vector.rows(), batchRows);
          assertEquals(whole.ordered(), split.ordered(), vector.name() + " / " + batchRows);
          assertEquals(whole.unordered(), split.unordered(), vector.name() + " / " + batchRows);
          assertEquals(whole.rows(), split.rows());
        }
      }
    }
  }

  @Test
  void rowOrderChangesOnlyTheOrderedChecksum() throws IOException {
    try (BufferAllocator allocator = new RootAllocator()) {
      for (Vector vector : exportableVectors()) {
        if (vector.rows().size() < 2) {
          continue;
        }
        List<List<Object>> reversed = new ArrayList<>(vector.rows().reversed());
        ResultChecksum forward = checksum(allocator, vector.types(), vector.rows(), 2);
        ResultChecksum backward = checksum(allocator, vector.types(), reversed, 2);
        assertEquals(forward.unordered(), backward.unordered(), vector.name());
        assertNotEquals(forward.ordered(), backward.ordered(), vector.name());
      }
    }
  }

  @Test
  void anEmptyResultHasTheInitialChecksums() {
    ResultChecksum checksum = new ResultChecksum();
    checksum.reset();
    assertEquals(0, checksum.rows());
    assertEquals(ResultChecksum.K, checksum.ordered());
    assertEquals(0, checksum.unordered());
    assertTrue(ResultChecksum.hex(-1).equals("ffffffffffffffff"));
  }
}
