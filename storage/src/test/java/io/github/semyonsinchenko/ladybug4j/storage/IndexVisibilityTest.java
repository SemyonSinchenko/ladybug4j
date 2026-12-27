package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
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
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class IndexVisibilityTest {

  @Test
  void nativeAndRebuiltHashLookupsAgreeWithCheckpointedVisibility() {
    Path db = Fixtures.ROOT.resolve("node-scan/scan-deletes-db/scan-deletes-db");
    try (MemoryScope scope = MemoryScope.create("index-visibility", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      for (IndexCapabilities capabilities :
          List.of(IndexCapabilities.OPEN, IndexCapabilities.CLOSED)) {
        try (IndexFixtures.Opened opened = IndexFixtures.openAt(db, governor, scope, capabilities);
            IndexReadContext context = opened.store().newReadContext(governor)) {
          NodeTable table = opened.table("dl");
          Set<Long> visible = visibleOffsets(table, governor, scope);
          assertEquals(6863, visible.size());
          try (ValueVector key = longVector(governor, scope, 0)) {
            for (long offset = 0; offset < table.cardinality(); offset++) {
              key.setLong(0, offset);
              long result = table.lookupPrimaryKey(key, 0, context);
              if (visible.contains(offset)) {
                assertEquals(offset, result);
              } else {
                assertEquals(-1, result);
              }
            }
          }
          if (capabilities.nativeHash()) {
            // Deleted rows are still present in the native hash slots and are hidden on probe.
            assertTrue(context.metrics().snapshot().entriesHidden() > 0);
          }
          IndexDescriptor descriptor = table.indexDescriptor("_PK");
          assertEquals(
              capabilities.nativeHash() ? IndexAccessMode.NATIVE : IndexAccessMode.REBUILT,
              descriptor.effectiveMode());
        }
      }
    }
  }

  @Test
  void hiddenDuplicateDoesNotHideVisibleDuplicateOnEitherPath() {
    for (IndexCapabilities capabilities :
        List.of(IndexCapabilities.OPEN, IndexCapabilities.CLOSED)) {
      try (MemoryScope scope = MemoryScope.create("index-visibility-dup", ScopeRole.QUERY)) {
        MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
        try (IndexFixtures.Opened opened =
            IndexFixtures.openAt(IndexFixtures.database(), governor, scope, capabilities)) {
          NodeTable person = opened.table("Person");
          StorageIndex index = person.storageIndex("personFirstName");
          long[] out = new long[64];
          try (ValueVector key = stringVector(governor, scope, "Alice");
              IndexReadContext context = opened.store().newReadContext(governor)) {
            int count =
                index.lookupAll(key, 0, out, out.length, StorageIndex.Visibility.all(), context);
            assertEquals(49, count);
            long hidden = out[0];
            context.metrics().reset();
            int filtered =
                index.lookupAll(key, 0, out, out.length, offset -> offset != hidden, context);
            assertEquals(1, context.metrics().snapshot().entriesHidden());
            assertEquals(48, filtered);
            for (int i = 0; i < filtered; i++) {
              assertFalse(out[i] == hidden);
            }
          }
          assertEquals(
              capabilities.nativeArt() ? IndexAccessMode.NATIVE : IndexAccessMode.REBUILT,
              person.indexDescriptor("personFirstName").effectiveMode());
        }
      }
    }
  }

  private static Set<Long> visibleOffsets(
      NodeTable table, MemoryGovernor governor, MemoryScope scope) {
    Set<Long> visible = new HashSet<>();
    try (NodeTableScanState scan =
        TestReads.scan(table, List.of(NodeTable.INTERNAL_ID_COLUMN_ID))) {
      DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      chunk.setVector(
          0,
          ValueVector.allocate(
              scan.vectorLayouts().get(0), chunk.capacity(), chunk.state(), governor, scope));
      try {
        while (scan.next(chunk)) {
          for (int row = 0; row < chunk.rowCount(); row++) {
            InternalId id = chunk.vector(0).getId(row);
            visible.add(id.offset());
          }
        }
      } finally {
        chunk.close();
      }
      return visible;
    }
  }

  private static ValueVector longVector(MemoryGovernor governor, MemoryScope scope, long value) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector =
        ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope);
    vector.setLong(0, value);
    vector.setBaseAndCount(0, 1);
    return vector;
  }

  private static ValueVector stringVector(
      MemoryGovernor governor, MemoryScope scope, String value) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector = ValueVector.allocate(VectorLayout.utf8(false), 1, state, governor, scope);
    vector.appendUtf8(0, value.getBytes(StandardCharsets.UTF_8));
    vector.setBaseAndCount(0, 1);
    return vector;
  }
}
