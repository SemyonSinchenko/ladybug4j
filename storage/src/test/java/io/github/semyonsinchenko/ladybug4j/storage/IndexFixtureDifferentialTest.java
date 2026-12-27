package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Differential checks of native and rebuilt index paths against the reference-decoder facts. */
class IndexFixtureDifferentialTest {

  @Test
  void everyLookupAndRangeCaseMatchesNativeAndRebuiltPaths() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    List<Object> indexes = IndexFixtures.asList(manifest.get("indexes"));
    try (MemoryScope scope = MemoryScope.create("index-differential", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened nativeStore =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
          IndexFixtures.Opened rebuiltStore =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        for (Object raw : indexes) {
          Map<String, Object> indexFacts = IndexFixtures.asMap(raw);
          String table = String.valueOf(indexFacts.get("table"));
          String name = String.valueOf(indexFacts.get("name"));
          String keyType = String.valueOf(indexFacts.get("keyType"));
          int tableId = ((Number) indexFacts.get("tableId")).intValue();
          verifyLookups(
              nativeStore,
              rebuiltStore,
              governor,
              scope,
              tableId,
              table,
              name,
              keyType,
              IndexFixtures.asList(indexFacts.get("lookupCases")));
          verifyRanges(
              nativeStore,
              rebuiltStore,
              governor,
              scope,
              tableId,
              table,
              name,
              keyType,
              IndexFixtures.asList(indexFacts.get("rangeCases")));
        }
      }
    }
  }

  @Test
  void nullKeysAreMissesWithoutNativePageReads() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    List<Object> indexes = IndexFixtures.asList(manifest.get("indexes"));
    try (MemoryScope scope = MemoryScope.create("index-null-key", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened nativeStore =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
          IndexFixtures.Opened rebuiltStore =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        for (Object raw : indexes) {
          Map<String, Object> indexFacts = IndexFixtures.asMap(raw);
          int tableId = ((Number) indexFacts.get("tableId")).intValue();
          String name = String.valueOf(indexFacts.get("name"));
          String keyType = String.valueOf(indexFacts.get("keyType"));
          for (IndexFixtures.Opened opened : List.of(nativeStore, rebuiltStore)) {
            StorageIndex index = opened.store().storageIndex(tableId, name);
            if (index == null) {
              continue;
            }
            try (ValueVector nullKey = nullVector(keyType, governor, scope);
                IndexReadContext context = opened.store().newReadContext(governor)) {
              long[] out = new long[4];
              assertEquals(
                  0,
                  index.lookupAll(
                      nullKey, 0, out, out.length, StorageIndex.Visibility.all(), context));
              if (index.isPrimary()) {
                assertEquals(
                    -1, index.lookupPrimary(nullKey, 0, StorageIndex.Visibility.all(), context));
              }
              assertEquals(0, context.metrics().snapshot().pagesRead());
              assertEquals(0, context.metrics().snapshot().keysCompared());
            }
          }
        }
      }
    }
  }

  private static void verifyLookups(
      IndexFixtures.Opened nativeStore,
      IndexFixtures.Opened rebuiltStore,
      MemoryGovernor governor,
      MemoryScope scope,
      int tableId,
      String table,
      String name,
      String keyType,
      List<Object> cases) {
    for (Object raw : cases) {
      Map<String, Object> lookup = IndexFixtures.asMap(raw);
      Object key = lookup.get("key");
      long[] expected = offsets(IndexFixtures.asList(lookup.get("expectedOffsets")));
      long[] actualNative =
          lookup(nativeStore, governor, scope, tableId, name, keyType, key, expected.length + 4);
      long[] actualRebuilt =
          lookup(rebuiltStore, governor, scope, tableId, name, keyType, key, expected.length + 4);
      assertArrayEquals(expected, actualNative, table + "." + name + " native lookup " + key);
      assertArrayEquals(expected, actualRebuilt, table + "." + name + " rebuilt lookup " + key);
      List<ScannedRow> rows = scanRows(nativeStore, governor, scope, table, name, keyType);
      ScannedRow probe = ScannedRow.of(key, keyType);
      long[] scanned =
          rows.stream()
              .filter(row -> row.compareTo(probe) == 0)
              .mapToLong(ScannedRow::offset)
              .sorted()
              .toArray();
      assertArrayEquals(expected, scanned, table + "." + name + " SCAN lookup " + key);
    }
  }

  private static void verifyRanges(
      IndexFixtures.Opened nativeStore,
      IndexFixtures.Opened rebuiltStore,
      MemoryGovernor governor,
      MemoryScope scope,
      int tableId,
      String table,
      String name,
      String keyType,
      List<Object> cases) {
    for (Object raw : cases) {
      Map<String, Object> range = IndexFixtures.asMap(raw);
      Object lower = range.get("lower");
      Object upper = range.get("upper");
      boolean lowerInclusive = Boolean.TRUE.equals(range.get("lowerInclusive"));
      boolean upperInclusive = Boolean.TRUE.equals(range.get("upperInclusive"));
      int cap = ((Number) range.get("maxResults")).intValue();
      long[] expected = offsets(IndexFixtures.asList(range.get("expectedOffsets")));
      boolean expectedTruncated = Boolean.TRUE.equals(range.get("truncated"));
      long[] nativeOut = new long[cap];
      long[] rebuiltOut = new long[cap];
      int nativeCount;
      int rebuiltCount;
      try (ValueVector lowerVector = bound(lower, keyType, governor, scope);
          ValueVector upperVector = bound(upper, keyType, governor, scope);
          IndexReadContext nativeContext = nativeStore.store().newReadContext(governor);
          IndexReadContext rebuiltContext = rebuiltStore.store().newReadContext(governor)) {
        StorageIndex nativeIndex = nativeStore.store().storageIndex(tableId, name);
        StorageIndex rebuiltIndex = rebuiltStore.store().storageIndex(tableId, name);
        nativeCount =
            runRange(
                nativeIndex,
                lowerVector,
                upperVector,
                lowerInclusive,
                upperInclusive,
                nativeOut,
                cap,
                nativeContext);
        assertEquals(
            expectedTruncated,
            nativeContext.truncated(),
            table + "." + name + " native truncation " + lower + ".." + upper);
        rebuiltCount =
            runRange(
                rebuiltIndex,
                lowerVector,
                upperVector,
                lowerInclusive,
                upperInclusive,
                rebuiltOut,
                cap,
                rebuiltContext);
        assertEquals(
            expectedTruncated,
            rebuiltContext.truncated(),
            table + "." + name + " rebuilt truncation " + lower + ".." + upper);
      }
      long[] nativeActual = Arrays.copyOf(nativeOut, nativeCount);
      long[] rebuiltActual = Arrays.copyOf(rebuiltOut, rebuiltCount);
      assertArrayEquals(
          expected, nativeActual, table + "." + name + " native range " + lower + ".." + upper);
      assertArrayEquals(
          expected, rebuiltActual, table + "." + name + " rebuilt range " + lower + ".." + upper);

      List<ScannedRow> inRange = new ArrayList<>();
      ScannedRow lowerRow = lower == null ? null : ScannedRow.of(lower, keyType);
      ScannedRow upperRow = upper == null ? null : ScannedRow.of(upper, keyType);
      for (ScannedRow row : scanRows(nativeStore, governor, scope, table, name, keyType)) {
        boolean aboveLower =
            lowerRow == null
                || (lowerInclusive ? row.compareTo(lowerRow) >= 0 : row.compareTo(lowerRow) > 0);
        boolean belowUpper =
            upperRow == null
                || (upperInclusive ? row.compareTo(upperRow) <= 0 : row.compareTo(upperRow) < 0);
        if (aboveLower && belowUpper) {
          inRange.add(row);
        }
      }
      inRange.sort(Comparator.<ScannedRow>naturalOrder().thenComparingLong(ScannedRow::offset));
      long[] scanned = inRange.stream().limit(cap).mapToLong(ScannedRow::offset).toArray();
      assertArrayEquals(
          expected, scanned, table + "." + name + " SCAN range " + lower + ".." + upper);
      assertEquals(
          expectedTruncated,
          inRange.size() > cap,
          table + "." + name + " SCAN truncation " + lower + ".." + upper);
    }
  }

  /**
   * Range shapes beyond the oracle captures, checked native-versus-rebuilt-versus-SCAN through the
   * table's visibility: string bounds that are proper prefixes of stored keys, exclusive string
   * bounds, the empty string, the last-name index, negative and extreme {@code INT64} bounds, and
   * caps.
   */
  @Test
  void additionalRangeShapesAgreeAcrossNativeRebuiltAndScan() {
    List<RangeShape> shapes =
        List.of(
            new RangeShape("Person", "personFirstName", "STRING", "Ali", "Bob", false, true, 1000),
            new RangeShape(
                "Person", "personFirstName", "STRING", "Ali", "Alicf", true, false, 1000),
            new RangeShape(
                "Person", "personFirstName", "STRING", "Alice", "Carol", false, false, 1000),
            new RangeShape("Person", "personFirstName", "STRING", "", "Bo", true, false, 1000),
            new RangeShape("Person", "personFirstName", "STRING", "B", "C", false, false, 5),
            new RangeShape(
                "Person", "personFirstName", "STRING", "Alicez", null, false, true, 1000),
            new RangeShape(
                "Person", "personLastName", "STRING", "Jones", "Smith", true, true, 1000),
            new RangeShape(
                "Person", "personLastName", "STRING", "Jones", "Smith", false, false, 1000),
            new RangeShape("Person", "personLastName", "STRING", null, "Smith", true, false, 1000),
            new RangeShape("Person", "personLastName", "STRING", "Smith", null, false, true, 1000),
            new RangeShape("Person", "personLastName", "STRING", "J", "T", true, true, 7),
            new RangeShape("Place", "placeName", "STRING", "London", "Paris", false, false, 1000),
            new RangeShape("Place", "placeName", "STRING", "L", "P", true, true, 1000),
            new RangeShape("Tag", "tagName", "STRING", "Tag", "TagB", false, false, 1000),
            new RangeShape(
                "Comment", "commentLength", "INT64", Long.MIN_VALUE, 0L, true, true, 1000),
            new RangeShape("Comment", "commentLength", "INT64", -5L, 17L, false, false, 1000),
            new RangeShape(
                "Comment", "commentLength", "INT64", 1000L, Long.MAX_VALUE, false, true, 1000),
            new RangeShape(
                "Comment", "commentLength", "INT64", 0L, Long.MAX_VALUE, true, false, 1000),
            new RangeShape(
                "Comment", "commentLength", "INT64", Long.MIN_VALUE, Long.MAX_VALUE, true, true, 3),
            new RangeShape(
                "Person", "personBirthday", "DATE", "1950-07-05", "1955-01-25", false, false, 1000),
            new RangeShape("Person", "personBirthday", "DATE", "1960-01-01", null, true, true, 1));
    try (MemoryScope scope = MemoryScope.create("index-extra-ranges", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened nativeStore =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
          IndexFixtures.Opened rebuiltStore =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        for (RangeShape shape : shapes) {
          String label =
              shape.table()
                  + "."
                  + shape.index()
                  + " "
                  + shape.lower()
                  + ".."
                  + shape.upper()
                  + " ("
                  + shape.lowerInclusive()
                  + ","
                  + shape.upperInclusive()
                  + ") cap "
                  + shape.cap();
          NodeTable nativeTable = nativeStore.table(shape.table());
          NodeTable rebuiltTable = rebuiltStore.table(shape.table());
          assertEquals(
              IndexAccessMode.NATIVE, nativeTable.indexDescriptor(shape.index()).plannedMode());
          assertEquals(
              IndexAccessMode.REBUILT, rebuiltTable.indexDescriptor(shape.index()).plannedMode());
          long[] nativeOut = new long[shape.cap()];
          long[] rebuiltOut = new long[shape.cap()];
          int nativeCount;
          int rebuiltCount;
          boolean nativeTruncated;
          boolean rebuiltTruncated;
          try (ValueVector lowerVector = bound(shape.lower(), shape.keyType(), governor, scope);
              ValueVector upperVector = bound(shape.upper(), shape.keyType(), governor, scope);
              IndexReadContext nativeContext = nativeTable.newIndexReadContext(governor);
              IndexReadContext rebuiltContext = rebuiltTable.newIndexReadContext(governor)) {
            nativeCount =
                nativeTable.scanSecondaryRange(
                    shape.index(),
                    lowerVector,
                    lowerVector == null ? -1 : 0,
                    shape.lowerInclusive(),
                    upperVector,
                    upperVector == null ? -1 : 0,
                    shape.upperInclusive(),
                    nativeOut,
                    shape.cap(),
                    nativeContext);
            nativeTruncated = nativeContext.truncated();
            rebuiltCount =
                rebuiltTable.scanSecondaryRange(
                    shape.index(),
                    lowerVector,
                    lowerVector == null ? -1 : 0,
                    shape.lowerInclusive(),
                    upperVector,
                    upperVector == null ? -1 : 0,
                    shape.upperInclusive(),
                    rebuiltOut,
                    shape.cap(),
                    rebuiltContext);
            rebuiltTruncated = rebuiltContext.truncated();
          }
          List<ScannedRow> inRange = new ArrayList<>();
          ScannedRow lowerRow =
              shape.lower() == null ? null : ScannedRow.of(shape.lower(), shape.keyType());
          ScannedRow upperRow =
              shape.upper() == null ? null : ScannedRow.of(shape.upper(), shape.keyType());
          for (ScannedRow row :
              scanRows(
                  nativeStore, governor, scope, shape.table(), shape.index(), shape.keyType())) {
            boolean aboveLower =
                lowerRow == null
                    || (shape.lowerInclusive()
                        ? row.compareTo(lowerRow) >= 0
                        : row.compareTo(lowerRow) > 0);
            boolean belowUpper =
                upperRow == null
                    || (shape.upperInclusive()
                        ? row.compareTo(upperRow) <= 0
                        : row.compareTo(upperRow) < 0);
            if (aboveLower && belowUpper) {
              inRange.add(row);
            }
          }
          inRange.sort(Comparator.<ScannedRow>naturalOrder().thenComparingLong(ScannedRow::offset));
          long[] scanned =
              inRange.stream().limit(shape.cap()).mapToLong(ScannedRow::offset).toArray();
          assertArrayEquals(scanned, Arrays.copyOf(nativeOut, nativeCount), "native " + label);
          assertArrayEquals(scanned, Arrays.copyOf(rebuiltOut, rebuiltCount), "rebuilt " + label);
          assertEquals(inRange.size() > shape.cap(), nativeTruncated, "native truncation " + label);
          assertEquals(
              inRange.size() > shape.cap(), rebuiltTruncated, "rebuilt truncation " + label);
        }
      }
    }
  }

  /** A present bound holding a null value admits no row, as native {@code rangeScan} does. */
  @Test
  void nullValuedRangeBoundsReturnNoRowsWithoutPageReads() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    try (MemoryScope scope = MemoryScope.create("index-null-bound", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened nativeStore =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
          IndexFixtures.Opened rebuiltStore =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        for (Object raw : IndexFixtures.asList(manifest.get("indexes"))) {
          Map<String, Object> indexFacts = IndexFixtures.asMap(raw);
          if (!"ART".equals(indexFacts.get("type"))) {
            continue;
          }
          int tableId = ((Number) indexFacts.get("tableId")).intValue();
          String name = String.valueOf(indexFacts.get("name"));
          String keyType = String.valueOf(indexFacts.get("keyType"));
          for (IndexFixtures.Opened opened : List.of(nativeStore, rebuiltStore)) {
            StorageIndex index = opened.store().storageIndex(tableId, name);
            long[] out = new long[16];
            try (ValueVector nullBound = nullVector(keyType, governor, scope);
                IndexReadContext context = opened.store().newReadContext(governor)) {
              assertEquals(0, runRange(index, nullBound, null, true, true, out, 16, context), name);
              assertEquals(0, runRange(index, null, nullBound, true, true, out, 16, context), name);
              assertEquals(0, context.metrics().snapshot().pagesRead(), name);
              assertEquals(false, context.truncated(), name);
              assertThrows(
                  IllegalArgumentException.class,
                  () ->
                      index.scanRange(
                          nullBound,
                          -1,
                          true,
                          null,
                          -1,
                          true,
                          out,
                          16,
                          StorageIndex.Visibility.all(),
                          context),
                  name);
            }
          }
        }
      }
    }
  }

  private record RangeShape(
      String table,
      String index,
      String keyType,
      Object lower,
      Object upper,
      boolean lowerInclusive,
      boolean upperInclusive,
      int cap) {}

  private static int runRange(
      StorageIndex index,
      ValueVector lower,
      ValueVector upper,
      boolean lowerInclusive,
      boolean upperInclusive,
      long[] out,
      int cap,
      IndexReadContext context) {
    return index.scanRange(
        lower,
        lower == null ? -1 : 0,
        lowerInclusive,
        upper,
        upper == null ? -1 : 0,
        upperInclusive,
        out,
        cap,
        StorageIndex.Visibility.all(),
        context);
  }

  private static long[] lookup(
      IndexFixtures.Opened opened,
      MemoryGovernor governor,
      MemoryScope scope,
      int tableId,
      String name,
      String keyType,
      Object key,
      int cap) {
    long[] out = new long[cap];
    try (ValueVector vector = keyVector(key, keyType, governor, scope);
        IndexReadContext context = opened.store().newReadContext(governor)) {
      StorageIndex index = opened.store().storageIndex(tableId, name);
      int count = index.lookupAll(vector, 0, out, cap, StorageIndex.Visibility.all(), context);
      assertEquals(false, context.truncated());
      return Arrays.copyOf(out, count);
    }
  }

  private static ValueVector bound(
      Object value, String keyType, MemoryGovernor governor, MemoryScope scope) {
    return value == null ? null : keyVector(value, keyType, governor, scope);
  }

  private static ValueVector nullVector(
      String keyType, MemoryGovernor governor, MemoryScope scope) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector =
        switch (keyType) {
          case "STRING" -> ValueVector.allocate(VectorLayout.utf8(true), 1, state, governor, scope);
          case "DATE" ->
              ValueVector.allocate(VectorLayout.fixedWidth(4, true), 1, state, governor, scope);
          default ->
              ValueVector.allocate(VectorLayout.fixedWidth(8, true), 1, state, governor, scope);
        };
    vector.setNull(0);
    vector.setBaseAndCount(0, 1);
    return vector;
  }

  private static ValueVector keyVector(
      Object key, String keyType, MemoryGovernor governor, MemoryScope scope) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    if ("STRING".equals(keyType)) {
      ValueVector vector =
          ValueVector.allocate(VectorLayout.utf8(false), 1, state, governor, scope);
      vector.appendUtf8(0, String.valueOf(key).getBytes(StandardCharsets.UTF_8));
      vector.setBaseAndCount(0, 1);
      return vector;
    }
    if ("DATE".equals(keyType)) {
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 1, state, governor, scope);
      int days =
          key instanceof Number number
              ? number.intValue()
              : (int) LocalDate.parse(String.valueOf(key)).toEpochDay();
      vector.setInt(0, days);
      vector.setBaseAndCount(0, 1);
      return vector;
    }
    ValueVector vector =
        ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope);
    vector.setLong(0, ((Number) key).longValue());
    vector.setBaseAndCount(0, 1);
    return vector;
  }

  /** The SCAN path: every visible non-null row of the index column, decoded by a node scan. */
  private static List<ScannedRow> scanRows(
      IndexFixtures.Opened opened,
      MemoryGovernor governor,
      MemoryScope scope,
      String tableName,
      String indexName,
      String keyType) {
    NodeTable table = opened.table(tableName);
    int columnId = table.indexDescriptor(indexName).info().columnId();
    List<ScannedRow> rows = new ArrayList<>();
    try (NodeTableScanState scan =
        TestReads.scan(table, List.of(NodeTable.INTERNAL_ID_COLUMN_ID, columnId))) {
      DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
        chunk.setVector(
            slot,
            ValueVector.allocate(
                scan.vectorLayouts().get(slot), chunk.capacity(), chunk.state(), governor, scope));
      }
      try {
        while (scan.next(chunk)) {
          ValueVector values = chunk.vector(1);
          for (int row = 0; row < chunk.rowCount(); row++) {
            long offset = chunk.vector(0).getId(row).offset();
            if (values.isNull(row) || !table.isVisible(offset)) {
              continue;
            }
            rows.add(
                switch (keyType) {
                  case "STRING" ->
                      new ScannedRow(
                          offset, 0, values.utf8Bytes(row).toArray(ValueLayout.JAVA_BYTE));
                  case "DATE" -> new ScannedRow(offset, values.getInt(row), null);
                  default -> new ScannedRow(offset, values.getLong(row), null);
                });
          }
        }
      } finally {
        chunk.close();
      }
      return rows;
    }
  }

  /** One scanned key: signed integral order, or unsigned UTF-8 byte order for strings. */
  private record ScannedRow(long offset, long number, byte[] text)
      implements Comparable<ScannedRow> {
    static ScannedRow of(Object key, String keyType) {
      return switch (keyType) {
        case "STRING" ->
            new ScannedRow(-1, 0, String.valueOf(key).getBytes(StandardCharsets.UTF_8));
        case "DATE" ->
            new ScannedRow(
                -1,
                key instanceof Number number
                    ? number.intValue()
                    : LocalDate.parse(String.valueOf(key)).toEpochDay(),
                null);
        default -> new ScannedRow(-1, ((Number) key).longValue(), null);
      };
    }

    @Override
    public int compareTo(ScannedRow other) {
      return text != null
          ? Arrays.compareUnsigned(text, other.text)
          : Long.compare(number, other.number);
    }
  }

  private static long[] offsets(List<Object> values) {
    long[] out = new long[values.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = ((Number) values.get(i)).longValue();
    }
    return out;
  }
}
