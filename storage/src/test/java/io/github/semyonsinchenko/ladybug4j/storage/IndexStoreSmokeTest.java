package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class IndexStoreSmokeTest {

  @Test
  void opensLazilyAndLooksUpPrimaryAndSecondaryKeys() {
    try (MemoryScope scope = MemoryScope.create("index-smoke", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened = IndexFixtures.open("index-db", governor, scope)) {
        NodeTable person = opened.table("Person");
        IndexDescriptor pk = person.indexDescriptor("_PK");
        assertNotNull(pk);
        assertEquals(IndexAccessMode.NATIVE, pk.plannedMode());
        assertEquals(IndexAccessMode.NATIVE, pk.effectiveMode());
        assertEquals(0, opened.file().outstandingLeases());

        try (ValueVector key = longVector(governor, scope, 42)) {
          assertEquals(41, person.lookupPrimaryKey(key, 0));
          assertEquals(IndexAccessMode.NATIVE, person.indexDescriptor("_PK").effectiveMode());
        }

        try (ValueVector key = stringVector(governor, scope, "Alice")) {
          long[] out = new long[128];
          int count = person.lookupSecondary("personFirstName", key, 0, out, out.length);
          assertEquals(49, count);
          assertEquals(7, out[0]);
          assertEquals(
              IndexAccessMode.NATIVE, person.indexDescriptor("personFirstName").effectiveMode());
        }
      }
    }
  }

  static ValueVector longVector(MemoryGovernor governor, MemoryScope scope, long value) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector =
        ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope);
    vector.setLong(0, value);
    vector.setBaseAndCount(0, 1);
    return vector;
  }

  static ValueVector stringVector(MemoryGovernor governor, MemoryScope scope, String value) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector = ValueVector.allocate(VectorLayout.utf8(false), 1, state, governor, scope);
    vector.appendUtf8(0, value.getBytes(StandardCharsets.UTF_8));
    vector.setBaseAndCount(0, 1);
    return vector;
  }
}
