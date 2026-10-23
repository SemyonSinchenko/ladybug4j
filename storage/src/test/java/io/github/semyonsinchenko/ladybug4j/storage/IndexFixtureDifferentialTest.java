package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Arrays;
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
            long pagesBefore = index.metrics().snapshot().pagesRead();
            try (ValueVector nullKey = nullVector(keyType, governor, scope)) {
              long[] out = new long[4];
              assertEquals(
                  0, index.lookupAll(nullKey, 0, out, out.length, StorageIndex.Visibility.all()));
              assertEquals(pagesBefore, index.metrics().snapshot().pagesRead());
              if (index.isPrimary()) {
                assertEquals(-1, index.lookupPrimary(nullKey, 0, StorageIndex.Visibility.all()));
              }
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
          ValueVector upperVector = bound(upper, keyType, governor, scope)) {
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
                cap);
        assertEquals(
            expectedTruncated,
            nativeIndex.lastRangeTruncated(),
            table + "." + name + " native truncation " + lower + ".." + upper);
        rebuiltCount =
            runRange(
                rebuiltIndex,
                lowerVector,
                upperVector,
                lowerInclusive,
                upperInclusive,
                rebuiltOut,
                cap);
        assertEquals(
            expectedTruncated,
            rebuiltIndex.lastRangeTruncated(),
            table + "." + name + " rebuilt truncation " + lower + ".." + upper);
      }
      long[] nativeActual = Arrays.copyOf(nativeOut, nativeCount);
      long[] rebuiltActual = Arrays.copyOf(rebuiltOut, rebuiltCount);
      assertArrayEquals(
          expected, nativeActual, table + "." + name + " native range " + lower + ".." + upper);
      assertArrayEquals(
          expected, rebuiltActual, table + "." + name + " rebuilt range " + lower + ".." + upper);
    }
  }

  private static int runRange(
      StorageIndex index,
      ValueVector lower,
      ValueVector upper,
      boolean lowerInclusive,
      boolean upperInclusive,
      long[] out,
      int cap) {
    return index.scanRange(
        lower,
        lower == null ? -1 : 0,
        lowerInclusive,
        upper,
        upper == null ? -1 : 0,
        upperInclusive,
        out,
        cap,
        StorageIndex.Visibility.all());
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
    try (ValueVector vector = keyVector(key, keyType, governor, scope)) {
      StorageIndex index = opened.store().storageIndex(tableId, name);
      int count = index.lookupAll(vector, 0, out, cap, StorageIndex.Visibility.all());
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

  private static long[] offsets(List<Object> values) {
    long[] out = new long[values.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = ((Number) values.get(i)).longValue();
    }
    return out;
  }
}
