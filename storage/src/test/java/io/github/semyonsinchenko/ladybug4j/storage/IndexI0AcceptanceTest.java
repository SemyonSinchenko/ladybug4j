package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.util.List;
import org.junit.jupiter.api.Test;

/** I0 acceptance: every benchmark predicate index works through a disclosed REBUILT path. */
class IndexI0AcceptanceTest {

  private static final List<String> BENCHMARK_INDEXES =
      List.of(
          "personFirstName",
          "personLastName",
          "personBirthday",
          "placeName",
          "tagName",
          "commentLength");

  @Test
  void allBenchmarkIndexesAreFunctionalWithoutNativeClaims() {
    try (MemoryScope scope = MemoryScope.create("index-i0", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable person = opened.table("Person");
        for (String name : BENCHMARK_INDEXES) {
          IndexDescriptor descriptor = person.indexDescriptor(name);
          if (descriptor == null) {
            descriptor = descriptor(opened, name);
          }
          assertTrue(descriptor != null, name);
          assertEquals(IndexAccessMode.REBUILT, descriptor.plannedMode(), name);
          assertTrue(descriptor.selectable(), name);
          assertTrue(descriptor.supportsEquality(), name);
          assertEquals(
              descriptor.info().indexType().equals("ART"), descriptor.supportsRange(), name);
        }
        assertEquals(IndexAccessMode.REBUILT, person.indexDescriptor("_PK").plannedMode());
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
          assertEquals(IndexAccessMode.REBUILT, index.metrics().snapshot().mode(), name);
          assertEquals(IndexAccessMode.REBUILT, descriptor(opened, name).effectiveMode(), name);
        }
      }
    }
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
