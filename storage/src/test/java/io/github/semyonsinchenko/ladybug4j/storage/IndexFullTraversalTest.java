package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
          IndexReadContext context = opened.store().newReadContext(governor)) {
        NodeTable person = opened.table("Person");
        for (long id = 1; id <= 400; id++) {
          try (ValueVector key = longVector(governor, scope, id)) {
            assertEquals(id - 1, person.lookupPrimaryKey(key, 0, context));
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
                assertEquals(-1, chain.lookupPrimaryKey(key, 0, context));
              } else {
                long expected = ((Number) expectedOffsets.get(0)).longValue();
                assertEquals(expected, chain.lookupPrimaryKey(key, 0, context));
              }
            }
          }
        }

        for (NodeTable table : opened.tables().values()) {
          StorageIndex index = table.storageIndex("_PK");
          if (index instanceof HashIndex hash) {
            IndexStructureValidator.validateHashSlots(hash);
          }
        }

        for (String name : List.of("personFirstName", "personLastName", "personBirthday")) {
          verifyFullArtRange(person, name, governor, scope, context);
        }
        for (String name : List.of("placeName")) {
          verifyFullArtRange(opened.table("Place"), name, governor, scope, context);
        }
        for (String name : List.of("tagName")) {
          verifyFullArtRange(opened.table("Tag"), name, governor, scope, context);
        }
        for (String name : List.of("commentLength")) {
          verifyFullArtRange(opened.table("Comment"), name, governor, scope, context);
        }
      }
    }
  }

  @Test
  void fingerprintCollisionWithADifferentKeyIsSkipped() {
    try (MemoryScope scope = MemoryScope.create("index-fingerprint-collision", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
          IndexReadContext context = opened.store().newReadContext(governor)) {
        NodeTable person = opened.table("Person");
        HashIndex index = (HashIndex) person.storageIndex("_PK");
        // Person ids 1..400 are present. Find an absent key that lands in the same sub-index and
        // primary slot with the same fingerprint as a present key, so the probe must compare keys.
        Set<Long> occupied = new HashSet<>();
        for (long id = 1; id <= 400; id++) {
          occupied.add(probeSignature(index, id));
        }
        long collidingKey = -1;
        for (long candidate = 1_000_000; candidate < 50_000_000; candidate++) {
          if (occupied.contains(probeSignature(index, candidate))) {
            collidingKey = candidate;
            break;
          }
        }
        assertTrue(collidingKey > 0, "no fingerprint collision found in the search window");
        try (ValueVector key = longVector(governor, scope, collidingKey)) {
          context.metrics().reset();
          assertEquals(-1, person.lookupPrimaryKey(key, 0, context));
          assertTrue(
              context.metrics().snapshot().keysCompared() >= 1,
              "the colliding fingerprint must reach a key comparison");
          assertEquals(0, context.metrics().snapshot().entriesReturned());
        }
      }
    }
  }

  /** Sub-index, primary slot, and fingerprint packed into one value for collision search. */
  private static long probeSignature(HashIndex index, long key) {
    long hash = IndexKeyCodec.murmurHash64(key);
    int subIndex = (int) IndexKeyCodec.subIndex(hash);
    HashIndex.Header header = index.headers()[subIndex];
    long slot = IndexKeyCodec.primarySlot(hash, header.currentLevel, header.nextSplitSlotId);
    return ((long) subIndex << 48) | (slot << 8) | IndexKeyCodec.fingerprint(hash);
  }

  private static void verifyFullArtRange(
      NodeTable table,
      String indexName,
      MemoryGovernor governor,
      MemoryScope scope,
      IndexReadContext context) {
    IndexDescriptor descriptor = table.indexDescriptor(indexName);
    ValueVector lower = null;
    ValueVector upper = null;
    long[] out = new long[(int) table.cardinality() + 4];
    StorageIndex index = table.storageIndex(indexName);
    int count =
        index.scanRange(
            lower,
            -1,
            true,
            upper,
            -1,
            true,
            out,
            out.length,
            StorageIndex.Visibility.all(),
            context);
    long[] actual = Arrays.copyOf(out, count);
    long[] expected = expectedNonNulOffsets(table, descriptor.info().columnId(), governor, scope);
    Arrays.sort(expected);
    Arrays.sort(actual);
    assertArrayEquals(expected, actual, table.tableName() + "." + indexName);
    assertEquals(false, context.truncated());
  }

  private static long[] expectedNonNulOffsets(
      NodeTable table, int columnId, MemoryGovernor governor, MemoryScope scope) {
    TreeSet<Long> offsets = new TreeSet<>();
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

/**
 * Test-only structural walk of a loaded native hash index. It validates every reachable primary
 * slot chain and every overflow slot's validity mask and free chain.
 */
final class IndexStructureValidator {

  private IndexStructureValidator() {}

  static void validateHashSlots(HashIndex index) {
    HashIndexLayout layout = index.layout();
    HashIndex.Header[] headers = index.headers();
    if (headers == null) {
      return;
    }
    HashIndex.ArrayGeometry[] arrays = index.arrays();
    IndexMetrics metrics = new IndexMetrics();
    int allowed = (1 << layout.slotCapacity()) - 1;
    for (int subIndex = 0; subIndex < HashIndexLayout.SUB_INDEXES; subIndex++) {
      HashIndex.Header header = headers[subIndex];
      if (header == null) {
        continue;
      }
      HashIndex.ArrayGeometry primary = arrays[subIndex];
      HashIndex.ArrayGeometry overflow = arrays[HashIndexLayout.SUB_INDEXES + subIndex];
      for (int slotId = 0; slotId < primary.numElements; slotId++) {
        Slot slot = readSlot(index.file(), primary, slotId, layout, metrics);
        requireValidMask(subIndex, slotId, slot.validity, allowed);
        if (slot.validity == 0 && slot.nextOverflow == HashIndexLayout.INVALID_OVERFLOW_SLOT) {
          continue;
        }
        Set<Long> visited = new HashSet<>();
        long next = slot.nextOverflow;
        while (next != HashIndexLayout.INVALID_OVERFLOW_SLOT) {
          if (next < 0 || next >= overflow.numElements) {
            throw new AssertionError(
                "hash sub-index " + subIndex + " overflow link " + next + " leaves the array");
          }
          if (!visited.add(next)) {
            throw new AssertionError(
                "hash sub-index " + subIndex + " overflow chain cycles at " + next);
          }
          Slot overflowSlot = readSlot(index.file(), overflow, (int) next, layout, metrics);
          requireValidMask(subIndex, (int) next, overflowSlot.validity, allowed);
          next = overflowSlot.nextOverflow;
        }
      }
      for (int slotId = 0; slotId < overflow.numElements; slotId++) {
        Slot slot = readSlot(index.file(), overflow, slotId, layout, metrics);
        requireValidMask(subIndex, slotId, slot.validity, allowed);
      }
      Set<Long> freeVisited = new HashSet<>();
      long free = header.firstFreeOverflowSlotId;
      while (free != HashIndexLayout.INVALID_OVERFLOW_SLOT) {
        if (free < 0 || free >= overflow.numElements) {
          throw new AssertionError(
              "hash sub-index " + subIndex + " free link " + free + " leaves the array");
        }
        if (!freeVisited.add(free)) {
          throw new AssertionError("hash sub-index " + subIndex + " free chain cycles at " + free);
        }
        Slot freeSlot = readSlot(index.file(), overflow, (int) free, layout, metrics);
        requireValidMask(subIndex, (int) free, freeSlot.validity, allowed);
        if (freeSlot.validity != 0) {
          throw new AssertionError(
              "hash sub-index " + subIndex + " free slot " + free + " still has valid entries");
        }
        free = freeSlot.nextOverflow;
      }
    }
  }

  private static Slot readSlot(
      PageFile file,
      HashIndex.ArrayGeometry array,
      int slotId,
      HashIndexLayout layout,
      IndexMetrics metrics) {
    int page = (int) HashIndexLayout.slotPage(array.pages, slotId, layout.elementsPerPage());
    byte[] bytes = IndexPageReader.readPage(file, page, metrics);
    int offset = (slotId % layout.elementsPerPage()) * layout.slotStride();
    int validity = IndexKeyCodec.readIntLittleEndian(bytes, offset + 20);
    long nextOverflow = IndexKeyCodec.readLongLittleEndian(bytes, offset + 24);
    return new Slot(validity, nextOverflow);
  }

  private static void requireValidMask(int subIndex, int slotId, int validity, int allowed) {
    if ((validity & ~allowed) != 0) {
      throw new AssertionError(
          "hash sub-index "
              + subIndex
              + " slot "
              + slotId
              + " has validity mask 0x"
              + Integer.toHexString(validity)
              + " beyond capacity 0x"
              + Integer.toHexString(allowed));
    }
  }

  private record Slot(int validity, long nextOverflow) {}
}
