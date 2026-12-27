package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexConstraintType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexDefinitionType;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * I0 acceptance: every benchmark predicate index works through a disclosed NATIVE or REBUILT path.
 */
class IndexI0AcceptanceTest {

  private static final List<String> BENCHMARK_INDEXES =
      List.of(
          "personFirstName",
          "personLastName",
          "personBirthday",
          "placeName",
          "tagName",
          "commentLength");

  private static final Map<String, String> BENCHMARK_KEY_TYPES =
      Map.of(
          "personFirstName", "STRING",
          "personLastName", "STRING",
          "personBirthday", "DATE",
          "placeName", "STRING",
          "tagName", "STRING",
          "commentLength", "INT64");

  private static final Map<String, String> BENCHMARK_PROPERTIES =
      Map.of(
          "personFirstName", "firstName",
          "personLastName", "lastName",
          "personBirthday", "birthday",
          "placeName", "name",
          "tagName", "name",
          "commentLength", "length");

  @Test
  void allBenchmarkIndexesAreFunctionalOnNativeAndRebuiltPaths() {
    try (MemoryScope scope = MemoryScope.create("index-i0", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      for (IndexCapabilities capabilities :
          List.of(IndexCapabilities.OPEN, IndexCapabilities.CLOSED)) {
        IndexAccessMode expectedArtMode =
            capabilities.nativeArt() ? IndexAccessMode.NATIVE : IndexAccessMode.REBUILT;
        try (IndexFixtures.Opened opened =
            IndexFixtures.open("index-db", governor, scope, capabilities)) {
          NodeTable person = opened.table("Person");
          for (String name : BENCHMARK_INDEXES) {
            IndexDescriptor descriptor = person.indexDescriptor(name);
            if (descriptor == null) {
              descriptor = descriptor(opened, name);
            }
            assertTrue(descriptor != null, name);
            assertEquals(expectedArtMode, descriptor.plannedMode(), name);
            assertTrue(descriptor.selectable(), name);
            assertTrue(descriptor.supportsEquality(), name);
            assertEquals(
                descriptor.info().indexType().equals("ART"), descriptor.supportsRange(), name);
            assertEquals(IndexDefinitionType.BUILTIN, descriptor.definitionType(), name);
            assertTrue(descriptor.storageInfo() instanceof IndexStorageInfo.Art, name);
            assertEquals(BENCHMARK_KEY_TYPES.get(name), descriptor.keyType(), name);
            NodeTable owner = owner(opened, descriptor);
            assertEquals(
                BENCHMARK_PROPERTIES.get(name),
                owner.columnName(descriptor.info().columnId()),
                name);
            assertTrue(descriptor.estimatedRebuildBytes() > 0, name);
            assertTrue(
                descriptor
                    .accessPath()
                    .reason()
                    .contains(capabilities.nativeArt() ? "F2-ART gate open" : "F2-ART gate closed"),
                descriptor.accessPath().reason());
          }
          assertEquals(
              capabilities.nativeHash() ? IndexAccessMode.NATIVE : IndexAccessMode.REBUILT,
              person.indexDescriptor("_PK").plannedMode());
          assertEquals(IndexConstraintType.PRIMARY, person.indexDescriptor("_PK").constraintType());
          assertEquals(true, person.indexDescriptor("_PK").supportsEquality());
          assertEquals(false, person.indexDescriptor("_PK").supportsRange());
          IndexDescriptor firstName = descriptor(opened, "personFirstName");
          assertEquals(IndexConstraintType.SECONDARY_NON_UNIQUE, firstName.constraintType());
          assertEquals(true, firstName.supportsEquality());
          assertEquals(true, firstName.supportsRange());
          for (String name : BENCHMARK_INDEXES) {
            IndexDescriptor descriptor = descriptor(opened, name);
            StorageIndex index =
                opened.store().storageIndex(descriptor.info().tableId(), descriptor.info().name());
            assertTrue(index != null, name);
            assertEquals(expectedArtMode, index.metrics().mode(), name);
            assertEquals(expectedArtMode, descriptor(opened, name).effectiveMode(), name);
          }
        }
      }
    }
  }

  @Test
  void benchmarkEqualityAndRangeAreServedThroughNodeTable() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    try (MemoryScope scope = MemoryScope.create("index-i0-queries", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      for (IndexCapabilities capabilities :
          List.of(IndexCapabilities.OPEN, IndexCapabilities.CLOSED)) {
        IndexAccessMode expectedMode =
            capabilities.nativeArt() ? IndexAccessMode.NATIVE : IndexAccessMode.REBUILT;
        try (IndexFixtures.Opened opened =
            IndexFixtures.open("index-db", governor, scope, capabilities)) {
          for (Object raw : IndexFixtures.asList(manifest.get("indexes"))) {
            Map<String, Object> facts = IndexFixtures.asMap(raw);
            String name = String.valueOf(facts.get("name"));
            if (!BENCHMARK_INDEXES.contains(name)) {
              continue;
            }
            String tableName = String.valueOf(facts.get("table"));
            String keyType = String.valueOf(facts.get("keyType"));
            NodeTable table = opened.table(tableName);
            Map<String, Object> lookup =
                IndexFixtures.asMap(IndexFixtures.asList(facts.get("lookupCases")).get(0));
            long[] expected = offsets(IndexFixtures.asList(lookup.get("expectedOffsets")));
            try (ValueVector key = keyVector(lookup.get("key"), keyType, governor, scope);
                IndexReadContext context = table.newIndexReadContext(governor)) {
              long[] out = new long[expected.length + 4];
              assertEquals(
                  expected.length,
                  table.lookupSecondary(name, key, 0, out, out.length, context),
                  tableName + "." + name);
              assertArrayEquals(
                  expected, Arrays.copyOf(out, expected.length), tableName + "." + name);
            }
            assertEquals(expectedMode, table.indexDescriptor(name).effectiveMode());

            List<Object> ranges = IndexFixtures.asList(facts.get("rangeCases"));
            if (ranges.isEmpty()) {
              continue;
            }
            Map<String, Object> range = IndexFixtures.asMap(ranges.get(0));
            int cap = ((Number) range.get("maxResults")).intValue();
            long[] rangeExpected = offsets(IndexFixtures.asList(range.get("expectedOffsets")));
            try (ValueVector lower = bound(range.get("lower"), keyType, governor, scope);
                ValueVector upper = bound(range.get("upper"), keyType, governor, scope);
                IndexReadContext context = table.newIndexReadContext(governor)) {
              long[] out = new long[Math.max(1, cap)];
              assertEquals(
                  rangeExpected.length,
                  table.scanSecondaryRange(
                      name,
                      lower,
                      0,
                      Boolean.TRUE.equals(range.get("lowerInclusive")),
                      upper,
                      0,
                      Boolean.TRUE.equals(range.get("upperInclusive")),
                      out,
                      cap,
                      context),
                  tableName + "." + name + " range");
              assertArrayEquals(
                  rangeExpected,
                  Arrays.copyOf(out, rangeExpected.length),
                  tableName + "." + name + " range");
              assertEquals(
                  Boolean.TRUE.equals(range.get("truncated")),
                  context.truncated(),
                  tableName + "." + name + " truncation");
            }
          }
        }
      }
    }
  }

  /**
   * A rebuild denied during a lookup degrades to a scan of the key column instead of failing; every
   * benchmark equality case returns its native-captured offsets, disclosed as {@code SCAN}, while a
   * range scan on the denied index still fails with the stable diagnostic.
   */
  @Test
  void deniedRebuildServesEqualityLookupsByScanningTheKeyColumn() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    try (MemoryScope scope = MemoryScope.create("index-i0-scan", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(1, new MemoryMetrics());
      MemoryGovernor keyGovernor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable person = opened.table("Person");
        assertEquals(null, person.storageIndex("personFirstName"));
        IndexDescriptor denied = person.indexDescriptor("personFirstName");
        assertFalse(denied.selectable());
        assertTrue(denied.scanLookups());
        assertEquals(IndexAccessMode.SCAN, denied.effectiveMode());
        assertTrue(denied.accessPath().reason().contains("rebuild denied"));
        int cases = 0;
        for (Object raw : IndexFixtures.asList(manifest.get("indexes"))) {
          Map<String, Object> facts = IndexFixtures.asMap(raw);
          String name = String.valueOf(facts.get("name"));
          if (!BENCHMARK_INDEXES.contains(name)) {
            continue;
          }
          String keyType = String.valueOf(facts.get("keyType"));
          NodeTable table = opened.table(String.valueOf(facts.get("table")));
          for (Object lookupRaw : IndexFixtures.asList(facts.get("lookupCases"))) {
            Map<String, Object> lookup = IndexFixtures.asMap(lookupRaw);
            long[] expected = offsets(IndexFixtures.asList(lookup.get("expectedOffsets")));
            try (ValueVector key = keyVector(lookup.get("key"), keyType, keyGovernor, scope);
                IndexReadContext context = table.newIndexReadContext(keyGovernor)) {
              long[] out = new long[expected.length + 4];
              assertEquals(
                  expected.length,
                  table.lookupSecondary(name, key, 0, out, out.length, context),
                  name + " " + lookup.get("key"));
              assertArrayEquals(expected, Arrays.copyOf(out, expected.length), name);
              IndexMetrics.Snapshot read = context.metrics().snapshot();
              assertEquals(IndexAccessMode.SCAN, read.mode(), name);
              assertEquals(1, read.scanLookups(), name);
              assertEquals(expected.length, read.entriesReturned(), name);
              if (expected.length > 1) {
                assertEquals(
                    1, table.lookupSecondary(name, key, 0, out, 1, context), name + " capped");
                assertEquals(expected[0], out[0], name + " capped");
                assertTrue(context.truncated(), name + " capped");
              }
              cases++;
            }
            assertEquals(IndexAccessMode.SCAN, table.indexDescriptor(name).effectiveMode());
            assertTrue(table.indexDescriptor(name).scanLookups(), name);
          }
        }
        assertTrue(cases >= BENCHMARK_INDEXES.size(), "every benchmark index has a lookup case");
        try (ValueVector key = IndexStoreSmokeTest.longVector(keyGovernor, scope, 42);
            ValueVector missing = IndexStoreSmokeTest.longVector(keyGovernor, scope, -7);
            ValueVector lower = keyVector("A", "STRING", keyGovernor, scope);
            ValueVector upper = keyVector("C", "STRING", keyGovernor, scope);
            IndexReadContext context = person.newIndexReadContext(keyGovernor)) {
          assertEquals(41, person.lookupPrimaryKey(key, 0, context));
          assertEquals(-1, person.lookupPrimaryKey(missing, 0, context));
          assertTrue(person.indexDescriptor("_PK").scanLookups());
          long[] out = new long[4];
          UnsupportedFeatureException range =
              assertThrows(
                  UnsupportedFeatureException.class,
                  () ->
                      person.scanSecondaryRange(
                          "personFirstName", lower, 0, true, upper, 0, false, out, 4, context));
          assertEquals("LBJ-storage-index", range.diagnosticId());
          assertTrue(range.getMessage().contains("SCAN"), range.getMessage());
        }
        assertEquals(0, governor.outstandingBytes(), "no denied rebuild byte stays reserved");
      }
    }
  }

  @Test
  void aNullKeyEqualsNothingOnADeniedRebuild() {
    try (MemoryScope scope = MemoryScope.create("index-i0-scan-null", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(1, new MemoryMetrics());
      MemoryGovernor keyGovernor = new MemoryGovernor(64L << 20, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED);
          ValueVector key =
              ValueVector.allocate(
                  VectorLayout.utf8(true),
                  1,
                  DataChunkState.create(1, keyGovernor, scope),
                  keyGovernor,
                  scope);
          IndexReadContext context = opened.table("Person").newIndexReadContext(keyGovernor)) {
        key.setNull(0);
        key.setBaseAndCount(0, 1);
        long[] out = new long[4];
        assertEquals(
            0,
            opened
                .table("Person")
                .lookupSecondary("personFirstName", key, 0, out, out.length, context));
        assertEquals(IndexAccessMode.SCAN, context.metrics().snapshot().mode());
        assertEquals(1, context.metrics().snapshot().rebuildDenials());
      }
    }
  }

  private static ValueVector keyVector(
      Object value, String keyType, MemoryGovernor governor, MemoryScope scope) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    if ("STRING".equals(keyType)) {
      ValueVector vector =
          ValueVector.allocate(VectorLayout.utf8(false), 1, state, governor, scope);
      vector.appendUtf8(0, String.valueOf(value).getBytes(StandardCharsets.UTF_8));
      vector.setBaseAndCount(0, 1);
      return vector;
    }
    if ("DATE".equals(keyType)) {
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(4, false), 1, state, governor, scope);
      int days =
          value instanceof Number number
              ? number.intValue()
              : (int) LocalDate.parse(String.valueOf(value)).toEpochDay();
      vector.setInt(0, days);
      vector.setBaseAndCount(0, 1);
      return vector;
    }
    ValueVector vector =
        ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope);
    vector.setLong(0, ((Number) value).longValue());
    vector.setBaseAndCount(0, 1);
    return vector;
  }

  private static ValueVector bound(
      Object value, String keyType, MemoryGovernor governor, MemoryScope scope) {
    return value == null ? null : keyVector(value, keyType, governor, scope);
  }

  private static long[] offsets(List<Object> values) {
    long[] out = new long[values.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = ((Number) values.get(i)).longValue();
    }
    return out;
  }

  private static NodeTable owner(IndexFixtures.Opened opened, IndexDescriptor descriptor) {
    return opened.tables().get(descriptor.info().tableId());
  }

  private static IndexDescriptor descriptor(IndexFixtures.Opened opened, String name) {
    for (IndexDescriptor descriptor : opened.store().descriptors(0)) {
      if (descriptor.info().name().equals(name)) {
        return descriptor;
      }
    }
    for (NodeTable table : opened.tables().values()) {
      IndexDescriptor descriptor = table.indexDescriptor(name);
      if (descriptor != null) {
        return descriptor;
      }
    }
    return null;
  }
}
