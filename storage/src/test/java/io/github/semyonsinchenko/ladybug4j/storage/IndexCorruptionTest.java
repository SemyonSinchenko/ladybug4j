package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Every derived negative fixture must fail deterministically while F2 gates are open. */
class IndexCorruptionTest {

  @Test
  void everyNegativeFixtureFailsWithTheRecordedTrigger() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    List<Object> negatives = IndexFixtures.asList(manifest.get("negatives"));
    try (MemoryScope scope = MemoryScope.create("index-corruption", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      for (Object raw : negatives) {
        Map<String, Object> negative = IndexFixtures.asMap(raw);
        String name = String.valueOf(negative.get("name"));
        String expected = String.valueOf(negative.get("expectedErrorContains"));
        Map<String, Object> trigger = IndexFixtures.asMap(negative.get("trigger"));
        String op = String.valueOf(trigger.get("op"));
        RuntimeException failure;
        if (op.equals("open")) {
          failure =
              assertThrows(
                  RuntimeException.class, () -> IndexFixtures.openNegative(name, governor, scope));
        } else {
          failure = triggerFailure(name, trigger, governor, scope);
        }
        assertTrue(
            failure.getMessage() != null && failure.getMessage().contains(expected),
            name + ": expected message containing " + expected + ", got " + failure);
        if (name.startsWith("hash-impossible") || name.equals("hash-entry-count-overflow")) {
          assertTrue(
              failure.getMessage().contains("header page"),
              name + ": sub-index failures name their source page: " + failure.getMessage());
        }
      }
    }
  }

  @Test
  void failedNativeLoadNeverContinuesToClaimNative() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    Map<String, Object> negative = null;
    for (Object raw : IndexFixtures.asList(manifest.get("negatives"))) {
      Map<String, Object> candidate = IndexFixtures.asMap(raw);
      if (candidate.get("name").equals("hash-invalid-validity-mask")) {
        negative = candidate;
      }
    }
    assertTrue(negative != null);
    Map<String, Object> trigger = IndexFixtures.asMap(negative.get("trigger"));
    try (MemoryScope scope = MemoryScope.create("index-failed-native", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.openNegative("hash-invalid-validity-mask", governor, scope)) {
        NodeTable table = opened.table("Person");
        IndexDescriptor before = table.indexDescriptor("_PK");
        assertEquals(IndexAccessMode.NATIVE, before.plannedMode());
        assertEquals(IndexAccessMode.SCAN, before.effectiveMode());
        try (ValueVector key = vector(trigger.get("key"), "INT64", governor, scope);
            IndexReadContext context = opened.store().newReadContext(governor)) {
          assertThrows(RuntimeException.class, () -> table.lookupPrimaryKey(key, 0, context));
        }
        IndexDescriptor after = table.indexDescriptor("_PK");
        assertEquals(IndexAccessMode.SCAN, after.effectiveMode());
        assertFalse(after.selectable());
        assertThrows(RuntimeException.class, () -> table.storageIndex("_PK"));
        assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
      }
    }
  }

  @Test
  void outOfRangeOverflowLinkFailsTheProbe(@TempDir Path tempDir) throws IOException {
    Map<String, Object> cycle = negative("hash-broken-overflow");
    long linkOffset = mutationOffset(cycle);
    Path db = patchedCopy(tempDir, linkOffset, littleEndian(1L << 40, 8));
    long key = ((Number) IndexFixtures.asMap(cycle.get("trigger")).get("key")).longValue();
    RuntimeException failure = lookupPrimaryFailure(db, "Chain", key);
    assertTrue(failure.getMessage().contains("leaves sub-index"), failure.getMessage());
  }

  @Test
  void fingerprintThatDisagreesWithItsKeyIsCorruption(@TempDir Path tempDir) throws IOException {
    Map<String, Object> mask = negative("hash-invalid-validity-mask");
    long slotOffset = mutationOffset(mask) - 20;
    byte[] base = IndexFixtures.readBytes(IndexFixtures.database());
    byte flipped = (byte) (base[(int) slotOffset] ^ 0xFF);
    Path db = patchedCopy(tempDir, slotOffset, new byte[] {flipped});
    long key = ((Number) IndexFixtures.asMap(mask.get("trigger")).get("key")).longValue();
    RuntimeException failure = lookupPrimaryFailure(db, "Person", key);
    assertTrue(failure.getMessage().contains("stores fingerprint"), failure.getMessage());
  }

  @Test
  void nativeDuplicateVisiblePrimaryKeyIsCorruption(@TempDir Path tempDir) throws IOException {
    // The Chain overflow slot holds several colliding keys; give entry 1 entry 0's key and
    // fingerprint so one probe sees two visible rows for the same primary key.
    long slotOffset = mutationOffset(negative("hash-broken-overflow")) - 24;
    byte[] base = IndexFixtures.readBytes(IndexFixtures.database());
    int slot = (int) slotOffset;
    int validity = IndexKeyCodec.readIntLittleEndian(base, slot + 20);
    assertEquals(0b11, validity & 0b11, "the overflow slot needs two valid entries");
    long firstKey = IndexKeyCodec.readLongLittleEndian(base, slot + 32);
    Path db = tempDir.resolve("index-db");
    Files.copy(IndexFixtures.database(), db);
    write(db, slotOffset + 1, new byte[] {base[slot]});
    write(db, slotOffset + 32 + 16, littleEndian(firstKey, 8));
    RuntimeException failure = lookupPrimaryFailure(db, "Chain", firstKey);
    assertTrue(failure.getMessage().contains("duplicate visible key"), failure.getMessage());
  }

  @Test
  void partialNonLastDiskArrayHeaderPageIsCorruption(@TempDir Path tempDir) throws IOException {
    // Move one header from the first collection page to the last: the total stays 512, but native
    // addresses header i at page i / 255, so every later array would shift.
    List<Object> headerPages = null;
    for (Object raw : IndexFixtures.asList(IndexFixtures.manifest().get("indexes"))) {
      Map<String, Object> facts = IndexFixtures.asMap(raw);
      if (facts.get("table").equals("Person") && facts.get("name").equals("_PK")) {
        headerPages =
            IndexFixtures.asList(
                IndexFixtures.asMap(facts.get("facts")).get("diskArrayHeaderPages"));
      }
    }
    assertEquals(3, headerPages.size());
    long countField = HashIndexLayout.DISK_ARRAY_HEADERS_PER_PAGE * 16L + 4;
    long firstCount = ((Number) headerPages.get(0)).longValue() * 4096 + countField;
    long lastCount = ((Number) headerPages.get(2)).longValue() * 4096 + countField;
    byte[] base = IndexFixtures.readBytes(IndexFixtures.database());
    assertEquals(255, IndexKeyCodec.readIntLittleEndian(base, (int) firstCount));
    assertEquals(2, IndexKeyCodec.readIntLittleEndian(base, (int) lastCount));
    Path db = tempDir.resolve("index-db");
    Files.copy(IndexFixtures.database(), db);
    write(db, firstCount, littleEndian(254, 4));
    write(db, lastCount, littleEndian(3, 4));
    RuntimeException failure = lookupPrimaryFailure(db, "Person", 1);
    assertTrue(failure instanceof FormatException, failure.toString());
    assertTrue(failure.getMessage().contains("only the last header page"), failure.getMessage());
  }

  @Test
  void outOfRangeHashRowOffsetFailsBeforePublication(@TempDir Path tempDir) throws IOException {
    Map<String, Object> mask = negative("hash-invalid-validity-mask");
    long slotOffset = mutationOffset(mask) - 20;
    Path db = patchedCopy(tempDir, slotOffset + 32 + 8, littleEndian(1L << 40, 8));
    long key = ((Number) IndexFixtures.asMap(mask.get("trigger")).get("key")).longValue();
    RuntimeException failure = lookupPrimaryFailure(db, "Person", key);
    assertTrue(failure.getMessage().contains("cardinality"), failure.getMessage());
  }

  @Test
  void artTreeThatEndsBeforeOrAfterItsDeclaredSizeIsRejected() {
    try (MemoryScope scope = MemoryScope.create("index-art-tree-size", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened = IndexFixtures.open("index-db", governor, scope)) {
        NodeTable person = opened.table("Person");
        IndexDescriptor descriptor = person.indexDescriptor("personFirstName");
        IndexStorageInfo.Art art = (IndexStorageInfo.Art) descriptor.storageInfo();
        for (long treeSize : new long[] {art.treeSize() - 1, art.treeSize() + 1}) {
          IndexStorageInfo.Art wrong =
              new IndexStorageInfo.Art(art.startPageIdx(), art.numPages(), treeSize);
          assertThrows(
              FormatException.class,
              () ->
                  ArtIndexLoader.load(
                      descriptor.info(),
                      wrong,
                      IndexKeyEncoding.STRING,
                      person.cardinality(),
                      opened.file(),
                      scope,
                      new IndexMetrics()),
              "tree size " + treeSize);
          assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
        }
      }
    }
  }

  private static RuntimeException lookupPrimaryFailure(Path db, String tableName, long key) {
    try (MemoryScope scope = MemoryScope.create("index-patched", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
              IndexFixtures.openAt(db, governor, scope, IndexCapabilities.OPEN);
          IndexReadContext context = opened.store().newReadContext(governor);
          ValueVector vector = vector(key, "INT64", governor, scope)) {
        NodeTable table = opened.table(tableName);
        RuntimeException failure =
            assertThrows(RuntimeException.class, () -> table.lookupPrimaryKey(vector, 0, context));
        assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
        assertEquals(IndexAccessMode.SCAN, table.indexDescriptor("_PK").effectiveMode());
        return failure;
      }
    }
  }

  private static Map<String, Object> negative(String name) {
    for (Object raw : IndexFixtures.asList(IndexFixtures.manifest().get("negatives"))) {
      Map<String, Object> negative = IndexFixtures.asMap(raw);
      if (negative.get("name").equals(name)) {
        return negative;
      }
    }
    throw new AssertionError("manifest has no negative " + name);
  }

  private static long mutationOffset(Map<String, Object> negative) {
    return ((Number) IndexFixtures.asMap(negative.get("mutation")).get("offset")).longValue();
  }

  private static Path patchedCopy(Path tempDir, long offset, byte[] bytes) throws IOException {
    Path db = tempDir.resolve("index-db");
    Files.copy(IndexFixtures.database(), db);
    write(db, offset, bytes);
    return db;
  }

  private static void write(Path db, long offset, byte[] bytes) throws IOException {
    try (FileChannel channel = FileChannel.open(db, StandardOpenOption.WRITE)) {
      channel.write(ByteBuffer.wrap(bytes), offset);
    }
  }

  private static byte[] littleEndian(long value, int width) {
    byte[] out = new byte[width];
    for (int i = 0; i < width; i++) {
      out[i] = (byte) (value >>> (8 * i));
    }
    return out;
  }

  private static RuntimeException triggerFailure(
      String name, Map<String, Object> trigger, MemoryGovernor governor, MemoryScope scope) {
    try (IndexFixtures.Opened opened = IndexFixtures.openNegative(name, governor, scope)) {
      try {
        String tableName = String.valueOf(trigger.get("table"));
        String indexName = String.valueOf(trigger.get("index"));
        NodeTable table = opened.table(tableName);
        StorageIndex index = table.storageIndex(indexName);
        if (String.valueOf(trigger.get("op")).equals("lookup")) {
          Object key = trigger.get("key");
          try (ValueVector vector =
                  vector(key, String.valueOf(trigger.get("keyType")), governor, scope);
              IndexReadContext context = opened.store().newReadContext(governor)) {
            long[] out = new long[8];
            if (index == null) {
              // An index refused at open serves no structure; a lookup reports why.
              table.lookupSecondary(indexName, vector, 0, out, out.length, context);
            } else {
              index.lookupAll(vector, 0, out, out.length, StorageIndex.Visibility.all(), context);
            }
          }
        }
        throw new AssertionError(name + " did not fail");
      } catch (RuntimeException expected) {
        assertEquals(
            TestPageCaches.CACHE_LEASES,
            opened.file().outstandingLeases(),
            name + " leaked a page lease");
        return expected;
      }
    }
  }

  private static ValueVector vector(
      Object key, String keyType, MemoryGovernor governor, MemoryScope scope) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    if ("STRING".equals(keyType)) {
      ValueVector vector =
          ValueVector.allocate(VectorLayout.utf8(false), 1, state, governor, scope);
      vector.appendUtf8(0, String.valueOf(key).getBytes(StandardCharsets.UTF_8));
      vector.setBaseAndCount(0, 1);
      return vector;
    }
    ValueVector vector =
        ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope);
    vector.setLong(0, ((Number) key).longValue());
    vector.setBaseAndCount(0, 1);
    return vector;
  }
}
