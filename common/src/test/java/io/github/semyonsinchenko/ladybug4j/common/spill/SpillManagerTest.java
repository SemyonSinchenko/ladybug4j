package io.github.semyonsinchenko.ladybug4j.common.spill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.stream.Stream;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Change 137, common/spill "Spilling is off unless a directory is configured", "Spill root layout
 * and ownership", "Spill files are removed on every path" and "Spill quota and disk space".
 */
@Timeout(120)
class SpillManagerTest {

  @TempDir Path temp;

  private static SpillColumns longs(MemoryGovernor governor, MemoryScope scope, int rows) {
    SpillColumns columns = new SpillColumns(governor, scope, 0);
    columns.fixed(
        SpillColumns.field("v", new ArrowType.Int(64, true), "INT64"),
        8,
        new long[rows],
        new boolean[rows]);
    return columns;
  }

  private static long entries(Path directory) throws IOException {
    try (Stream<Path> files = Files.list(directory)) {
      return files.count();
    }
  }

  @Test
  void spillingOffTouchesNoFile() throws IOException {
    SpillManager off = SpillManager.open(SpillOptions.OFF);
    assertFalse(off.enabled());
    assertThrows(IllegalStateException.class, () -> off.openExecution(1));
    off.close();
    assertEquals(0, entries(temp));
  }

  @Test
  void invalidOptionsFailBeforeAnythingIsCreated() throws IOException {
    Path file = Files.writeString(temp.resolve("a file"), "x");
    assertThrows(IllegalArgumentException.class, () -> new SpillOptions(temp, -1));
    assertThrows(IllegalArgumentException.class, () -> new SpillOptions(null, 10));
    IllegalArgumentException notDirectory =
        assertThrows(
            IllegalArgumentException.class, () -> SpillManager.open(new SpillOptions(file, 0)));
    assertTrue(notDirectory.getMessage().contains("is not a directory"));
    assertEquals(1, entries(temp));
  }

  @Test
  void aMissingDirectoryIsCreatedAndEachDatabaseOwnsItsDirectory() throws IOException {
    Path root = temp.resolve("missing/spill");
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(1L << 30, metrics);
    MemoryScope scope = MemoryScope.create("spill test", ScopeRole.QUERY);
    try (SpillManager first = SpillManager.open(new SpillOptions(root, 0));
        SpillManager second = SpillManager.open(new SpillOptions(root, 0))) {
      assertTrue(Files.isDirectory(root));
      assertNotEquals(first.ownerDirectory(), second.ownerDirectory());
      SpillColumns columns = longs(governor, scope, 10);
      SpillDirectory a = first.openExecution(7);
      SpillDirectory b = second.openExecution(7);
      try (SpillWriter w = a.newArrowFile("x", columns.schema(), metrics)) {
        w.write(columns.batch(10));
        w.finish();
      }
      try (SpillWriter w = b.newArrowFile("x", columns.schema(), metrics)) {
        w.write(columns.batch(10));
        w.finish();
      }
      assertTrue(Files.exists(first.ownerDirectory().resolve("exec-7")));
      assertTrue(Files.exists(second.ownerDirectory().resolve("exec-7")));
      a.close();
      assertFalse(Files.exists(first.ownerDirectory().resolve("exec-7")));
      assertEquals(1, entries(second.ownerDirectory().resolve("exec-7")));
      assertEquals(0, first.usedBytes());
      assertTrue(second.usedBytes() > 0);
      b.close();
      assertEquals(0, second.usedBytes());
      columns.close();
    }
    assertEquals(0, entries(root), "close removes the owner directories");
    scope.close();
    governor.close();
  }

  @Test
  void labelsCannotLeaveTheDirectory() {
    MemoryMetrics metrics = new MemoryMetrics();
    try (SpillManager manager = SpillManager.open(new SpillOptions(temp, 0))) {
      SpillDirectory directory = manager.openExecution(1);
      for (String label : new String[] {"../x", "a/b", "/abs", "..", "", "a".repeat(65)}) {
        assertThrows(
            SpillException.class,
            () ->
                directory.newArrowFile(
                    label,
                    new org.apache.arrow.vector.types.pojo.Schema(java.util.List.of()),
                    metrics),
            label);
      }
      assertFalse(Files.exists(directory.path()), "nothing was created");
      directory.close();
    }
  }

  @Test
  void staleOwnerDirectoriesAreRemovedAndLiveOnesKept() throws IOException {
    Path root = Files.createDirectories(temp.resolve("spill"));
    // An owner directory of an ended process: its lock file exists, nobody holds it.
    Path stale = Files.createDirectories(root.resolve("ladybug4j-spill-1-dead"));
    Files.createFile(stale.resolve(SpillManager.LOCK_FILE));
    Files.writeString(stale.resolve("left.arrows"), "x");
    // An owner directory whose lock a live database holds; here this JVM stands in for it.
    Path live = Files.createDirectories(root.resolve("ladybug4j-spill-2-live"));
    Files.writeString(live.resolve("kept.arrows"), "x");
    // Other entries are never touched.
    Path unrelated = Files.writeString(root.resolve("ladybug4j-database.lbdb"), "db");
    try (FileChannel channel =
            FileChannel.open(
                live.resolve(SpillManager.LOCK_FILE),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE);
        FileLock lock = channel.lock()) {
      try (SpillManager manager = SpillManager.open(new SpillOptions(root, 0))) {
        assertFalse(Files.exists(stale));
        assertTrue(Files.exists(live.resolve("kept.arrows")));
        assertTrue(Files.exists(unrelated));
        assertTrue(Files.exists(manager.ownerDirectory()));
      }
      assertTrue(lock.isValid());
    }
  }

  @Test
  void theQuotaBoundsSpillBytesAndLeavesNoPartialFile() throws IOException {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(1L << 30, metrics);
    MemoryScope scope = MemoryScope.create("spill test", ScopeRole.QUERY);
    try (SpillManager manager = SpillManager.open(new SpillOptions(temp, 4096))) {
      SpillDirectory directory = manager.openExecution(3);
      SpillColumns columns = longs(governor, scope, 1000);
      SpillWriter writer = directory.newArrowFile("big", columns.schema(), metrics);
      SpillException failure =
          assertThrows(SpillException.class, () -> writer.write(columns.batch(1000)));
      assertTrue(failure.getMessage().contains("quota of 4096 bytes"), failure.getMessage());
      writer.close();
      assertFalse(Files.exists(writer.path()));
      assertEquals(0, manager.usedBytes());
      directory.close();
      columns.close();
    }
    scope.close();
    governor.close();
  }
}
