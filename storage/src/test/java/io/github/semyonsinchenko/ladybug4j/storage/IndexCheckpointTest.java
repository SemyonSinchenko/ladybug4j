package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Lazily built indexes validate the checkpoint fingerprint after their last read: a rebuild that
 * overlaps a rewrite publishes nothing and stays retryable, and a load on a stale database fails
 * before it reads an index page. Every change is written to a temp copy of the index fixture.
 */
@Timeout(60)
class IndexCheckpointTest {

  @TempDir Path tempDir;

  private Path quietCopy() throws IOException {
    Path copy = tempDir.resolve("index-db");
    Files.copy(IndexFixtures.database(), copy);
    Files.setLastModifiedTime(
        copy, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1) - 7));
    return copy;
  }

  /** Rewrites one non-header page in place with its own bytes: the modification time moves. */
  private static void rewritePage(Path path) {
    try (FileChannel channel =
        FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      ByteBuffer page = ByteBuffer.allocate(NativeFormat.PAGE_SIZE);
      channel.read(page, NativeFormat.PAGE_SIZE);
      page.flip();
      channel.write(page, NativeFormat.PAGE_SIZE);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void aRebuildOverlappingARewritePublishesNothingAndStaysRetryable() throws Exception {
    Path path = quietCopy();
    try (MemoryScope scope = MemoryScope.create("index-checkpoint", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L << 20, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.openAt(
              path,
              governor,
              scope,
              IndexCapabilities.CLOSED,
              IndexStore.DEFAULT_LOAD_WAIT,
              () -> rewritePage(path))) {
        NodeTable person = opened.table("Person");
        long derivedBefore = governor.outstandingBytes();
        DatabaseChangedException changed =
            assertThrows(
                DatabaseChangedException.class, () -> person.storageIndex("personFirstName"));
        assertTrue(changed.firstDetection());
        IndexSlot slot = opened.store().slot(person.tableId(), "personFirstName");
        assertNull(slot.published(), "the slot holds no index");
        assertEquals(derivedBefore, governor.outstandingBytes(), "DERIVED bytes released");
        assertEquals(0, opened.cache().status().outstandingPins(), "page pins released");
        assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
        assertTrue(opened.file().isStale());
        // Not marked failed: a retry fails on the stale state, not as an unusable index.
        DatabaseChangedException retry =
            assertThrows(
                DatabaseChangedException.class, () -> person.storageIndex("personFirstName"));
        assertFalse(retry.firstDetection());
        assertFalse(
            person.indexDescriptor("personFirstName").effectiveMode() == IndexAccessMode.REBUILT);
        assertEquals(derivedBefore, governor.outstandingBytes());
      }
    }
  }

  @Test
  void aLoadOnAStaleDatabaseFailsBeforeAnyIndexPageIsRead() throws Exception {
    Path path = quietCopy();
    try (MemoryScope scope = MemoryScope.create("index-stale", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L << 20, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.openAt(path, governor, scope, IndexCapabilities.OPEN)) {
        NodeTable person = opened.table("Person");
        rewritePage(path);
        assertThrows(
            DatabaseChangedException.class,
            () -> opened.file().requireUnchanged(new byte[NativeFormat.PAGE_SIZE]));
        long loads = opened.cache().status().loads();
        for (String name : new String[] {"_PK", "personFirstName"}) {
          DatabaseChangedException stale =
              assertThrows(DatabaseChangedException.class, () -> person.storageIndex(name));
          assertFalse(stale.firstDetection(), name);
          IndexSlot slot = opened.store().slot(person.tableId(), name);
          assertNull(slot.published(), name);
          assertEquals(0, slot.metrics().pagesRead(), name + ": no index page was read");
        }
        assertEquals(loads, opened.cache().status().loads(), "no page reached the cache");
        assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
      }
    }
  }

  @Test
  void anUnchangedFileLoadsAndRebuildsAsBefore() throws Exception {
    Path path = quietCopy();
    try (MemoryScope scope = MemoryScope.create("index-unchanged", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L << 20, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.openAt(path, governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable person = opened.table("Person");
        assertTrue(person.storageIndex("personFirstName") instanceof RebuiltOrderedIndex);
        assertEquals(
            IndexAccessMode.REBUILT, person.indexDescriptor("personFirstName").effectiveMode());
        assertFalse(opened.file().isStale());
      }
    }
  }
}
