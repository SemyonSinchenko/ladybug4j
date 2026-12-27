package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class InMemoryPrimaryKeyTest {

  private static InMemoryTables tables(boolean index) {
    TestCatalog schema =
        new TestCatalog()
            .node("I", "id", property("id", LogicalTypeId.INT64))
            .node("S", "name", property("name", LogicalTypeId.STRING));
    InMemoryTables.Builder builder =
        InMemoryTables.builder(schema)
            .column("I", "id", 30L, -5L, 12L, 7L)
            .column("S", "name", "pear", "apple", "", "apples")
            .deleted("I", 3)
            .deleted("S", 0);
    if (!index) {
      builder.withoutPrimaryKeyIndex("I").withoutPrimaryKeyIndex("S");
    }
    return builder.build();
  }

  private static long lookup(NodeTableSource table, ValueVector keys, int position) {
    try (IndexProbeContext context = table.newIndexReadContext(InMemoryReads.MEMORY)) {
      long offset = table.lookupPrimaryKey(keys, position, context);
      assertEquals(IndexAccessMode.REBUILT, context.metrics().snapshot().mode());
      assertTrue(context.metrics().snapshot().keysCompared() > 0 || keys.isNull(position));
      return offset;
    }
  }

  @Test
  void int64KeysHitMissAndHideDeletedRows() {
    NodeTableSource table = tables(true).nodeTable("I");
    try (DataChunk chunk = InMemoryReads.chunk(List.of(VectorLayout.fixedWidth(8, true)))) {
      long[] keys = {30, -5, 12, 7, 99, Long.MIN_VALUE};
      chunk.reset(keys.length + 1);
      var view = chunk.vector(0).openWriteView(0, keys.length + 1);
      view.fillAllValid();
      for (int i = 0; i < keys.length; i++) {
        view.setLong(i, keys[i]);
      }
      view.setNull(keys.length);
      chunk.vector(0).setBaseAndCount(0, keys.length + 1);
      ValueVector vector = chunk.vector(0);
      assertEquals(0, lookup(table, vector, 0));
      assertEquals(1, lookup(table, vector, 1));
      assertEquals(2, lookup(table, vector, 2));
      assertEquals(-1, lookup(table, vector, 3), "deleted row");
      assertEquals(-1, lookup(table, vector, 4), "absent key");
      assertEquals(-1, lookup(table, vector, 5), "absent key");
      assertEquals(-1, lookup(table, vector, 6), "null key");
    }
  }

  @Test
  void stringKeysCompareUtf8Bytes() {
    NodeTableSource table = tables(true).nodeTable("S");
    String[] keys = {"apple", "", "apples", "pear", "appl", "zebra"};
    try (DataChunk chunk = InMemoryReads.chunk(List.of(VectorLayout.utf8(true)))) {
      chunk.reset(keys.length);
      ValueVector vector = chunk.vector(0);
      for (int i = 0; i < keys.length; i++) {
        vector.appendUtf8(i, keys[i].getBytes(StandardCharsets.UTF_8));
      }
      vector.setBaseAndCount(0, keys.length);
      assertEquals(1, lookup(table, vector, 0));
      assertEquals(2, lookup(table, vector, 1));
      assertEquals(3, lookup(table, vector, 2));
      assertEquals(-1, lookup(table, vector, 3), "deleted row");
      assertEquals(-1, lookup(table, vector, 4), "absent key");
      assertEquals(-1, lookup(table, vector, 5), "absent key");
    }
  }

  @Test
  void theIndexDisclosesARebuiltAccessMode() {
    IndexDescriptor descriptor = tables(true).nodeTable("I").indexDescriptor("_PK");
    assertEquals(IndexAccessMode.REBUILT, descriptor.plannedMode());
    assertEquals(IndexAccessMode.REBUILT, descriptor.effectiveMode());
    assertTrue(descriptor.selectable());
    assertTrue(descriptor.primary());
    assertEquals("INT64", descriptor.keyType());
    assertEquals(null, tables(true).nodeTable("I").indexDescriptor("other"));
  }

  @Test
  void withoutAnIndexTheDescriptorDisclosesAScanAndLookupsRefuse() {
    NodeTableSource table = tables(false).nodeTable("I");
    IndexDescriptor descriptor = table.indexDescriptor("_PK");
    assertEquals(IndexAccessMode.SCAN, descriptor.plannedMode());
    assertEquals(IndexAccessMode.SCAN, descriptor.effectiveMode());
    assertFalse(descriptor.selectable());
    try (DataChunk chunk = InMemoryReads.chunk(List.of(VectorLayout.fixedWidth(8, true)));
        IndexProbeContext context = table.newIndexReadContext(InMemoryReads.MEMORY)) {
      chunk.reset(1);
      assertThrows(
          UnsupportedFeatureException.class,
          () -> table.lookupPrimaryKey(chunk.vector(0), 0, context));
    }
  }
}
