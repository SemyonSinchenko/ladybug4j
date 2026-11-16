package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Change 112: every STRUCT, MAP and UNION column of {@code scan-struct-db} decodes its captured
 * native values. The expected values are the committed recipe values after the native SET updates,
 * and the generator verified them against its byte-level decode.
 */
class StructScanFixtureTest {

  private static final String DB = "scan-struct-db";
  private static final MemoryGovernor GOVERNOR = new MemoryGovernor(1L << 34, new MemoryMetrics());
  private static final MemoryScope SCOPE = MemoryScope.create("struct-scan", ScopeRole.QUERY);

  @Test
  void everyStructMapAndUnionValueEqualsTheNativeValue() {
    List<List<Object>> expected = expectedRows();
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "S")) {
      NodeTable table = opened.table();
      assertEquals(3000, table.cardinality());
      assertEquals(
          VectorLayout.Form.STRUCT, table.scanVectorLayouts(new int[] {1}).getFirst().form());
      assertEquals(
          VectorLayout.Form.LIST, table.scanVectorLayouts(new int[] {5}).getFirst().form());
      assertEquals(
          VectorLayout.Form.DENSE_UNION, table.scanVectorLayouts(new int[] {7}).getFirst().form());
      assertEquals(
          VectorLayout.Form.FIXED_LIST, table.scanVectorLayouts(new int[] {4}).getFirst().form());
      try (NodeTableScanState scan = TestReads.scan(table, allColumns(table))) {
        DataChunk chunk = chunkFor(scan);
        try {
          int row = 0;
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++, row++) {
              List<Object> want = expected.get(row);
              assertEquals(want.get(0), chunk.vector(0).getLong(i), "id row " + row);
              for (int c = 1; c < want.size(); c++) {
                assertEquals(
                    convert(want.get(c), table.columnType(c).type()),
                    NestedTestValues.read(chunk.vector(c).view(), i),
                    table.columnName(c) + " row " + row);
              }
            }
          }
          assertEquals(3000, row);
        } finally {
          chunk.close();
        }
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @Test
  void aSemiMaskedScanDecodesOnlyTheSelectedNestedRows() {
    List<List<Object>> expected = expectedRows();
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "S")) {
      NodeTable table = opened.table();
      SemiMask mask = TestSemiMasks.create(3000);
      List<Integer> selected = new ArrayList<>();
      for (int id = 0; id < 3000; id += 1 + id % 5) {
        mask.mask(id);
        selected.add(id);
      }
      mask.enable();
      try (NodeTableScanState scan =
          TestReads.scan(table, List.of(0, 1, 3, 4, 5, 7, 8), Map.of(), mask)) {
        DataChunk chunk = chunkFor(scan);
        try {
          int seen = 0;
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++, seen++) {
              int id = selected.get(seen);
              assertEquals(id, chunk.vector(0).getLong(i), "id");
              int slot = 1;
              for (int c : List.of(1, 3, 4, 5, 7, 8)) {
                assertEquals(
                    convert(expected.get(id).get(c), table.columnType(c).type()),
                    NestedTestValues.read(chunk.vector(slot).view(), i),
                    table.columnName(c) + " id " + id);
                slot++;
              }
            }
          }
          assertEquals(selected.size(), seen);
        } finally {
          chunk.close();
        }
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @SuppressWarnings("unchecked")
  private static List<List<Object>> expectedRows() {
    Map<String, Object> doc =
        (Map<String, Object>)
            NodeScanFixtures.MiniJson.parse(
                NodeScanFixtures.root().resolve(DB + "/expected-values.json"));
    assertEquals("ladybug4j.struct-scan-expected-values/1", doc.get("schema"));
    return (List<List<Object>>) (List<?>) doc.get("rows");
  }

  /** Converts one committed JSON recipe value into the {@link NestedTestValues} form. */
  @SuppressWarnings("unchecked")
  private static Object convert(Object json, LogicalType type) {
    if (json == null) {
      return null;
    }
    return switch (type.extraTypeInfo()) {
      case LogicalType.StructTypeInfo struct -> {
        if (type.id() == LogicalTypeId.UNION) {
          Map<String, Object> value = (Map<String, Object>) json;
          String tag = (String) value.get("tag");
          int index = -1;
          for (int i = 1; i < struct.fields().size(); i++) {
            if (struct.fields().get(i).name().equals(tag)) {
              index = i - 1;
              break;
            }
          }
          if (index < 0) {
            throw new AssertionError("no union member " + tag);
          }
          yield union(index, convert(value.get("value"), struct.fields().get(index + 1).type()));
        }
        List<Object> fields = (List<Object>) json;
        List<Object> out = new ArrayList<>(fields.size());
        for (int i = 0; i < fields.size(); i++) {
          out.add(convert(fields.get(i), struct.fields().get(i).type()));
        }
        yield struct(out.toArray());
      }
      case LogicalType.ListTypeInfo listInfo -> {
        LogicalType entry = listInfo.child();
        List<Object> elements = (List<Object>) json;
        List<Object> out = new ArrayList<>(elements.size());
        if (type.id() == LogicalTypeId.MAP) {
          LogicalType.StructField key =
              ((LogicalType.StructTypeInfo) entry.extraTypeInfo()).fields().get(0);
          LogicalType.StructField value =
              ((LogicalType.StructTypeInfo) entry.extraTypeInfo()).fields().get(1);
          for (Object element : elements) {
            List<Object> pair = (List<Object>) element;
            out.add(struct(convert(pair.get(0), key.type()), convert(pair.get(1), value.type())));
          }
        } else {
          for (Object element : elements) {
            out.add(convert(element, entry));
          }
        }
        yield out;
      }
      case LogicalType.ArrayTypeInfo array -> {
        List<Object> elements = (List<Object>) json;
        List<Object> out = new ArrayList<>(elements.size());
        for (Object element : elements) {
          out.add(convert(element, array.child()));
        }
        yield out;
      }
      case LogicalType.DecimalTypeInfo decimal -> json;
      case LogicalType.None none -> json;
    };
  }

  private static List<Integer> allColumns(NodeTable table) {
    List<Integer> ids = new ArrayList<>();
    for (int c = 0; c < table.columnCount(); c++) {
      ids.add(c);
    }
    return ids;
  }

  private static DataChunk chunkFor(NodeTableScanState scan) {
    DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, GOVERNOR, SCOPE);
    for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              scan.vectorLayouts().get(slot), chunk.capacity(), chunk.state(), GOVERNOR, SCOPE));
    }
    return chunk;
  }

  @Test
  void everyNativeColumnCaptureMatchesTheDecodedValues() {
    Map<String, Object> entry = databaseEntry();
    List<Map<String, Object>> captures = (List<Map<String, Object>>) entry.get("captures");
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open(DB, "S")) {
      NodeTable table = opened.table();
      try (NodeTableScanState scan = TestReads.scan(table, allColumns(table))) {
        DataChunk chunk = chunkFor(scan);
        try {
          List<List<Object>> decoded = new ArrayList<>();
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++) {
              List<Object> row = new ArrayList<>();
              for (int c = 1; c < table.columnCount(); c++) {
                row.add(NestedTestValues.read(chunk.vector(c).view(), i));
              }
              decoded.add(row);
            }
          }
          assertEquals(3000, decoded.size());
          for (Map<String, Object> capture : captures) {
            String label = (String) capture.get("label");
            List<List<Object>> rows = captureRows((String) capture.get("expectedRowsFile"));
            if (label.startsWith("column-S-") || label.startsWith("union-tag-S-")) {
              assertEquals(3000, rows.size(), label);
            }
            if (label.startsWith("column-S-")) {
              String name = label.substring("column-S-".length());
              int column = columnId(table, name);
              for (int id = 0; id < rows.size(); id++) {
                List<Object> expected = rows.get(id);
                assertEquals(
                    expected.get(0) == null ? "" : expected.get(0),
                    String.valueOf(id),
                    label + " id " + id);
                String want = expected.get(1) == null ? "" : (String) expected.get(1);
                assertEquals(
                    want,
                    render(decoded.get(id).get(column - 1), table.columnType(column).type()),
                    label + " row " + id);
              }
            } else if (label.startsWith("union-tag-S-")) {
              String name = label.substring("union-tag-S-".length());
              int column = columnId(table, name);
              LogicalType.StructTypeInfo union =
                  (LogicalType.StructTypeInfo) table.columnType(column).type().extraTypeInfo();
              for (int id = 0; id < rows.size(); id++) {
                Object value = decoded.get(id).get(column - 1);
                String want = rows.get(id).get(1) == null ? "" : (String) rows.get(id).get(1);
                String tag =
                    value == null
                        ? ""
                        : union
                            .fields()
                            .get(
                                ((io.github.semyonsinchenko.ladybug4j.common.testing
                                                .NestedTestValues.Union)
                                            value)
                                        .tag()
                                    + 1)
                            .name();
                assertEquals(want, tag, label + " row " + id);
              }
            }
          }
        } finally {
          chunk.close();
        }
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }

  @Test
  void recordedStructNegativesFailOrMaskAsSpecified(@TempDir Path tempDir) throws Exception {
    Map<String, Object> entry = databaseEntry();
    List<Map<String, Object>> negatives = structNegatives();
    assertTrue(negatives.size() >= 3, "recorded struct negatives");
    for (Map<String, Object> record : negatives) {
      Map<String, Object> mutation = (Map<String, Object>) record.get("mutation");
      int offset = ((Number) mutation.get("absoluteOffset")).intValue();
      byte[] original = hexBytes((String) mutation.get("originalBytes"));
      byte[] replacement = hexBytes((String) mutation.get("replacementBytes"));
      Path copy = tempDir.resolve((String) record.get("id") + ".db");
      Files.copy(NodeScanFixtures.db(DB), copy);
      byte[] bytes = Files.readAllBytes(copy);
      for (int i = 0; i < original.length; i++) {
        assertEquals(original[i], bytes[offset + i], "original bytes at " + offset);
      }
      System.arraycopy(replacement, 0, bytes, offset, replacement.length);
      Files.write(copy, bytes);
      if ("masked".equals(record.get("expectedOutcome"))) {
        long masked = 0;
        List<List<Object>> expected = expectedRows();
        try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(copy, "S")) {
          NodeTable table = opened.table();
          try (NodeTableScanState scan = TestReads.scan(table, List.of(0, 1))) {
            DataChunk chunk = chunkFor(scan);
            try {
              int id = 0;
              while (scan.next(chunk)) {
                for (int i = 0; i < chunk.rowCount(); i++, id++) {
                  if (expected.get(id).get(1) != null
                      && NestedTestValues.read(chunk.vector(1).view(), i) == null) {
                    masked++;
                    ValueVector struct = chunk.vector(1);
                    for (int k = 0; k < struct.childCount(); k++) {
                      assertTrue(
                          struct.child(k).isNull(i),
                          "field " + k + " of the masked struct row " + id + " reads null");
                    }
                  }
                }
              }
            } finally {
              chunk.close();
            }
          }
          assertEquals(0, opened.cache().status().outstandingPins());
        }
        assertEquals(1, masked, "exactly the patched row is masked");
      } else {
        String column = (String) record.get("column");
        try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(copy, "S")) {
          NodeTable table = opened.table();
          int columnId = columnId(table, column);
          FormatException failure =
              assertThrows(
                  FormatException.class,
                  () -> {
                    try (NodeTableScanState scan = TestReads.scan(table, List.of(0, columnId))) {
                      DataChunk chunk = chunkFor(scan);
                      try {
                        while (scan.next(chunk)) {
                          // keep scanning until the invalid tag or range is reached
                        }
                      } finally {
                        chunk.close();
                      }
                    }
                  });
          assertTrue(
              failure.getMessage().contains("tag") || failure.getMessage().contains("exceeds"),
              failure.getMessage());
          if ("struct-union-tag-out-of-range".equals(record.get("id"))) {
            String message = failure.getMessage();
            assertTrue(message.contains("names no member"), message);
            assertTrue(message.contains("S column u3 tag row 2999"), message);
            assertCorruptTagFailsASemiMaskedMorselBeforeAnyUnionWrite(opened, columnId);
          }
          assertEquals(0, opened.cache().status().outstandingPins());
        }
      }
    }
    assertTrue((Integer) ((Map<String, Object>) entry.get("nullParentFieldBytes")).size() >= 3);
  }

  /**
   * D3: a semi-mask splits the morsel holding the corrupt row 2999 into one-row runs, so a scan
   * that validated tags run by run would already have written the earlier runs' members. The whole
   * selection is validated first: the failing morsel writes no union row or member value.
   */
  private static void assertCorruptTagFailsASemiMaskedMorselBeforeAnyUnionWrite(
      NodeScanFixtures.Opened opened, int columnId) {
    NodeTable table = opened.table();
    SemiMask mask = TestSemiMasks.create(3000);
    int before = 0;
    for (int id = 0; id < 3000; id += 2) {
      mask.mask(id);
      if (id < 2048) {
        before++;
      }
    }
    mask.mask(2999);
    mask.enable();
    try (NodeTableScanState scan = TestReads.scan(table, List.of(0, columnId), Map.of(), mask)) {
      DataChunk chunk = chunkFor(scan);
      try {
        int published = 0;
        FormatException failure = null;
        try {
          while (scan.next(chunk)) {
            published += chunk.rowCount();
          }
        } catch (FormatException expected) {
          failure = expected;
        }
        assertTrue(failure != null, "the corrupt tag fails the semi-masked scan");
        assertTrue(failure.getMessage().contains("tag row 2999"), failure.getMessage());
        assertEquals(before, published, "only the morsels before the corrupt one are published");
        ValueVector union = chunk.vector(1);
        for (int k = 0; k < union.childCount(); k++) {
          assertEquals(0, union.child(k).count(), "member " + k + " of the failed morsel");
        }
      } finally {
        chunk.close();
      }
    }
    assertEquals(0, opened.cache().status().outstandingPins());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> databaseEntry() {
    Map<String, Object> manifest = (Map<String, Object>) NodeScanFixtures.manifest();
    return (Map<String, Object>) ((Map<String, Object>) manifest.get("databases")).get(DB);
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> structNegatives() {
    Map<String, Object> manifest = (Map<String, Object>) NodeScanFixtures.manifest();
    List<Map<String, Object>> out = new ArrayList<>();
    for (Object entry : (List<Object>) manifest.get("negatives")) {
      Map<String, Object> record = (Map<String, Object>) entry;
      if (DB.equals(record.get("sourceDb"))) {
        out.add(record);
      }
    }
    return out;
  }

  private static List<List<Object>> captureRows(String relative) {
    Map<String, Object> doc =
        (Map<String, Object>)
            NodeScanFixtures.MiniJson.parse(NodeScanFixtures.root().resolve(relative));
    return (List<List<Object>>) (List<?>) doc.get("rows");
  }

  private static int columnId(NodeTable table, String name) {
    for (int c = 1; c < table.columnCount(); c++) {
      if (table.columnName(c).equals(name)) {
        return c;
      }
    }
    throw new AssertionError("no column " + name);
  }

  private static byte[] hexBytes(String hex) {
    byte[] out = new byte[hex.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  /** Native CSV rendering of one nested value (empty for null). */
  @SuppressWarnings("unchecked")
  private static String render(Object value, LogicalType type) {
    if (value == null) {
      return "";
    }
    if (type.extraTypeInfo() instanceof LogicalType.StructTypeInfo struct) {
      if (type.id() == LogicalTypeId.UNION) {
        io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.Union union =
            (io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.Union) value;
        return render(union.value(), struct.fields().get(union.tag() + 1).type());
      }
      List<Object> fields =
          ((io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.Struct) value)
              .fields();
      StringBuilder out = new StringBuilder("{");
      for (int i = 0; i < fields.size(); i++) {
        if (i > 0) {
          out.append(", ");
        }
        out.append(struct.fields().get(i).name())
            .append(": ")
            .append(render(fields.get(i), struct.fields().get(i).type()));
      }
      return out.append('}').toString();
    }
    if (type.extraTypeInfo() instanceof LogicalType.ListTypeInfo listInfo) {
      List<Object> elements = (List<Object>) value;
      if (type.id() == LogicalTypeId.MAP) {
        LogicalType.StructTypeInfo entryType =
            (LogicalType.StructTypeInfo) listInfo.child().extraTypeInfo();
        StringBuilder out = new StringBuilder("{");
        for (int i = 0; i < elements.size(); i++) {
          if (i > 0) {
            out.append(", ");
          }
          List<Object> pair =
              ((io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.Struct)
                      elements.get(i))
                  .fields();
          out.append(render(pair.get(0), entryType.fields().get(0).type()))
              .append('=')
              .append(render(pair.get(1), entryType.fields().get(1).type()));
        }
        return out.append('}').toString();
      }
      return "[" + renderList(elements, listInfo.child()) + "]";
    }
    if (type.extraTypeInfo() instanceof LogicalType.ArrayTypeInfo array) {
      return "[" + renderList((List<Object>) value, array.child()) + "]";
    }
    return String.valueOf(value);
  }

  private static String renderList(List<Object> elements, LogicalType child) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < elements.size(); i++) {
      if (i > 0) {
        out.append(',');
      }
      out.append(render(elements.get(i), child));
    }
    return out.toString();
  }

  @Test
  void recordedPaddingMutationKeepsDecodedRows(@TempDir Path tempDir) throws Exception {
    Map<String, Object> entry = databaseEntry();
    Map<String, Object> mutation = (Map<String, Object>) entry.get("paddingMutation");
    int offset = ((Number) mutation.get("absoluteOffset")).intValue();
    byte[] original = hexBytes((String) mutation.get("originalBytes"));
    byte[] replacement = hexBytes((String) mutation.get("replacementBytes"));
    Path copy = tempDir.resolve("padding.db");
    Files.copy(NodeScanFixtures.db(DB), copy);
    byte[] bytes = Files.readAllBytes(copy);
    for (int i = 0; i < original.length; i++) {
      assertEquals(original[i], bytes[offset + i], "padding original byte");
    }
    System.arraycopy(replacement, 0, bytes, offset, replacement.length);
    Files.write(copy, bytes);
    List<List<Object>> expected = expectedRows();
    String column = (String) mutation.get("column");
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(copy, "S")) {
      NodeTable table = opened.table();
      int columnId = columnId(table, column);
      try (NodeTableScanState scan = TestReads.scan(table, List.of(0, columnId))) {
        DataChunk chunk = chunkFor(scan);
        try {
          int id = 0;
          while (scan.next(chunk)) {
            for (int i = 0; i < chunk.rowCount(); i++, id++) {
              assertEquals(
                  convert(expected.get(id).get(columnId), table.columnType(columnId).type()),
                  NestedTestValues.read(chunk.vector(1).view(), i),
                  column + " row " + id);
            }
          }
          assertEquals(3000, id);
        } finally {
          chunk.close();
        }
      }
      assertEquals(0, opened.cache().status().outstandingPins());
    }
  }
}
