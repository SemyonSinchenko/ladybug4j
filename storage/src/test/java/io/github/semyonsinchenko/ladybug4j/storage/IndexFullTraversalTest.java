package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** Exercises every reachable hash entry and every ART node through full lookups/range scans. */
class IndexFullTraversalTest {

  @Test
  void everyPrimaryHashEntryAndArtLeafIsReachable() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    try (MemoryScope scope = MemoryScope.create("index-full", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN)) {
        NodeTable person = opened.table("Person");
        for (long id = 1; id <= 400; id++) {
          try (ValueVector key = longVector(governor, scope, id)) {
            assertEquals(id - 1, person.lookupPrimaryKey(key, 0));
          }
        }
        NodeTable chain = opened.table("Chain");
        for (Object raw : IndexFixtures.asList(manifest.get("indexes"))) {
          Map<String, Object> facts = IndexFixtures.asMap(raw);
          if (!facts.get("table").equals("Chain") || !facts.get("name").equals("_PK")) {
            continue;
          }
          for (Object caseRaw : IndexFixtures.asList(facts.get("lookupCases"))) {
            Map<String, Object> lookup = IndexFixtures.asMap(caseRaw);
            List<Object> expectedOffsets = IndexFixtures.asList(lookup.get("expectedOffsets"));
            try (ValueVector key =
                longVector(governor, scope, ((Number) lookup.get("key")).longValue())) {
              if (expectedOffsets.isEmpty()) {
                assertEquals(-1, chain.lookupPrimaryKey(key, 0));
              } else {
                long expected = ((Number) expectedOffsets.get(0)).longValue();
                assertEquals(expected, chain.lookupPrimaryKey(key, 0));
              }
            }
          }
        }

        for (String name : List.of("personFirstName", "personLastName", "personBirthday")) {
          verifyFullArtRange(opened, person, name, governor, scope);
        }
        for (String name : List.of("placeName")) {
          verifyFullArtRange(opened, opened.table("Place"), name, governor, scope);
        }
        for (String name : List.of("tagName")) {
          verifyFullArtRange(opened, opened.table("Tag"), name, governor, scope);
        }
        for (String name : List.of("commentLength")) {
          verifyFullArtRange(opened, opened.table("Comment"), name, governor, scope);
        }
      }
    }
  }

  private static void verifyFullArtRange(
      IndexFixtures.Opened opened,
      NodeTable table,
      String indexName,
      MemoryGovernor governor,
      MemoryScope scope) {
    IndexDescriptor descriptor = table.indexDescriptor(indexName);
    ValueVector lower = null;
    ValueVector upper = null;
    long[] out = new long[(int) table.cardinality() + 4];
    StorageIndex index = table.storageIndex(indexName);
    int count =
        index.scanRange(
            lower, -1, true, upper, -1, true, out, out.length, StorageIndex.Visibility.all());
    long[] actual = Arrays.copyOf(out, count);
    long[] expected = expectedNonNulOffsets(table, descriptor.info().columnId(), governor, scope);
    Arrays.sort(expected);
    Arrays.sort(actual);
    assertArrayEquals(expected, actual, table.tableName() + "." + indexName);
    assertEquals(false, index.lastRangeTruncated());
  }

  private static long[] expectedNonNulOffsets(
      NodeTable table, int columnId, MemoryGovernor governor, MemoryScope scope) {
    TreeSet<Long> offsets = new TreeSet<>();
    NodeTableScanState scan = table.scan(List.of(NodeTable.INTERNAL_ID_COLUMN_ID, columnId));
    DataChunk chunk = DataChunk.create(SystemConfig.DEFAULT_VECTOR_CAPACITY, governor, scope);
    for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
      chunk.setVector(
          slot,
          ValueVector.allocate(
              scan.vectorLayouts().get(slot), chunk.capacity(), chunk.state(), governor, scope));
    }
    try {
      while (scan.next(chunk)) {
        for (int row = 0; row < chunk.rowCount(); row++) {
          if (!chunk.vector(1).isNull(row)) {
            offsets.add(chunk.vector(0).getId(row).offset());
          }
        }
      }
    } finally {
      chunk.close();
    }
    return offsets.stream().mapToLong(Long::longValue).toArray();
  }

  private static ValueVector longVector(MemoryGovernor governor, MemoryScope scope, long value) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector =
        ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope);
    vector.setLong(0, value);
    vector.setBaseAndCount(0, 1);
    return vector;
  }
}
