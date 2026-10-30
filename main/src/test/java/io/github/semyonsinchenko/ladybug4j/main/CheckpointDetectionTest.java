package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException.Component;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Checkpoint detection at the database level: a file rewritten while open reads it, between two
 * queries with no artifact left, or together with a pending WAL is refused with {@code
 * LBJ-storage-database-changed}; the database stays stale, and closing it releases everything. A
 * rewrite mid-stream fails the stream and releases its untaken batches, pins, and leases. Every
 * change is written to a temp copy of a fixture.
 */
@Timeout(60)
class CheckpointDetectionTest {

  private static final String QUERY = "MATCH (t:Tag) RETURN t.name";

  @TempDir Path tempDir;

  /** A copy whose modification time lies an hour back, so open does not wait. */
  private Path quietCopy() throws IOException {
    Path copy = tempDir.resolve("benchmark-small-db");
    Files.copy(TestDatabases.benchmark(), copy);
    Files.setLastModifiedTime(
        copy, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1) - 7));
    return copy;
  }

  /** Rewrites one non-header page in place with its own bytes: only the modification time moves. */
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

  private static List<String> openDescriptors(Path path) throws IOException {
    Path target = path.toRealPath();
    List<String> descriptors = new ArrayList<>();
    try (Stream<Path> fds = Files.list(Path.of("/proc/self/fd"))) {
      for (Path fd : fds.toList()) {
        try {
          if (Files.readSymbolicLink(fd).equals(target)) {
            descriptors.add(fd.getFileName().toString());
          }
        } catch (IOException vanished) {
          // A descriptor closed while listing.
        }
      }
    }
    return descriptors;
  }

  private static long rows(Connection connection) {
    try (QueryResults.Rows rows = QueryResults.materialize(connection.query(QUERY))) {
      return rows.rowCount();
    }
  }

  @Test
  void aRewriteDuringOpenRefusesOpenAndReleasesEverything() throws Exception {
    Path path = quietCopy();
    MemoryManager memory = new MemoryManager(256L << 20, Long.MAX_VALUE, Duration.ofSeconds(1));
    DatabaseChangedException changed =
        assertThrows(
            DatabaseChangedException.class,
            () -> Database.open(path, DatabaseOptions.defaults(), memory, () -> rewritePage(path)));
    assertEquals(DatabaseChangedException.DIAGNOSTIC, changed.diagnosticId());
    assertEquals(Set.of(Component.MODIFIED_TIME), changed.components());
    assertTrue(changed.getMessage().contains("modified time"), changed.getMessage());
    assertEquals(0, changed.getSuppressed().length, "no leak was reported");
    assertEquals(List.of(), memory.status().holders());
    assertEquals(0, memory.totalBytes());
    assertTrue(memory.isClosed());
    assertEquals(List.of(), openDescriptors(path), "the descriptor was closed");
  }

  @Test
  void aChangeBetweenQueriesFailsTheNextQueryBeforeAnyWorkerRuns() throws Exception {
    Path path = quietCopy();
    try (Database database = Database.open(path);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(QUERY);
      assertEquals(120, rows(connection));
      rewritePage(path);
      long loads = database.pageCacheStatus().loads();
      DatabaseChangedException changed =
          assertThrows(DatabaseChangedException.class, () -> connection.execute(statement));
      assertEquals(DatabaseChangedException.DIAGNOSTIC, changed.diagnosticId());
      assertTrue(changed.firstDetection());
      assertTrue(database.file().isStale());
      assertEquals(loads, database.pageCacheStatus().loads(), "no page was read");
      assertTrue(
          database.memoryStatus().holders().stream()
              .noneMatch(holder -> holder.name().startsWith("query ")),
          "no query governor stays open");
      DatabaseChangedException again =
          assertThrows(DatabaseChangedException.class, () -> connection.execute(statement));
      assertFalse(again.firstDetection());
      // A fresh connection fails the same way, before preparation reads statistics.
      try (Connection other = database.connect()) {
        assertThrows(DatabaseChangedException.class, () -> rows(other));
      }
      assertEquals(loads, database.pageCacheStatus().loads(), "still no page was read");
    }
  }

  @Test
  void aRewriteMidStreamReleasesUntakenBatchesPinsAndLeases() throws Exception {
    Path path = tempDir.resolve("bulk-db");
    Files.copy(TestDatabases.bulk(), path);
    Files.setLastModifiedTime(
        path, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1) - 7));
    DatabaseOptions oneWorker =
        DatabaseOptions.defaults()
            .withExecution(new ExecutionOptions(1, Duration.ofMinutes(2), Duration.ofSeconds(30)));
    try (Database database = Database.open(path, oneWorker);
        Connection connection = database.connect()) {
      int leases = database.file().outstandingLeases();
      try (QueryResult result = connection.query("MATCH (b:bulk) RETURN b.id")) {
        ResultBatch first = result.next();
        long firstBytes = first.retainedBytes();
        rewritePage(path);
        // One worker publishes into a hand-off of one batch and parks with one more held, so at
        // most two batches validated before the rewrite follow; the bulk table has eight or more.
        int delivered = 0;
        QueryExecutionException failure = null;
        while (failure == null) {
          try {
            ResultBatch batch = result.next();
            assertTrue(batch != null, "the stream ended although the file changed");
            delivered++;
            batch.close();
          } catch (QueryExecutionException changed) {
            failure = changed;
          }
        }
        assertTrue(delivered <= 2, delivered + " batches followed the rewrite");
        assertEquals(DatabaseChangedException.DIAGNOSTIC, failure.diagnosticId());
        assertTrue(result.awaitProductionEnded(TimeUnit.SECONDS.toNanos(20)));
        assertFalse(result.productionSucceeded());
        assertEquals(
            DatabaseChangedException.DIAGNOSTIC,
            assertThrows(QueryExecutionException.class, result::next).diagnosticId());
        assertTrue(first.getLong(0, 0) >= 0, "the taken batch stays readable");
        assertEquals(firstBytes, result.holder().governor().outstandingBytes());
        assertEquals(0, database.pageCacheStatus().outstandingPins(), "no page stays pinned");
        assertEquals(leases, database.file().outstandingLeases(), "leases back at the baseline");
        assertTrue(database.file().isStale());
        first.close();
      }
      assertThrows(
          DatabaseChangedException.class, () -> connection.query("MATCH (b:bulk) RETURN b.id"));
    }
  }

  @Test
  void aChangedFileWithAPendingWalReportsTheChange() throws Exception {
    Path path = quietCopy();
    try (Database database = Database.open(path);
        Connection connection = database.connect()) {
      assertEquals(120, rows(connection));
      rewritePage(path);
      Path wal = Path.of(path + ".wal");
      Files.write(wal, new byte[] {7});
      assertThrows(DatabaseChangedException.class, () -> rows(connection));
      assertTrue(database.file().isStale());
      Files.delete(wal);
    }
  }

  @Test
  void aStaleDatabaseClosesCleanly() throws Exception {
    Path path = quietCopy();
    Database database = Database.open(path);
    try (Connection connection = database.connect()) {
      assertEquals(120, rows(connection));
      rewritePage(path);
      assertThrows(DatabaseChangedException.class, () -> rows(connection));
    }
    assertEquals(1, openDescriptors(path).size());
    database.close();
    assertEquals(List.of(), openDescriptors(path), "close released the descriptor once");
    assertEquals(List.of(), database.memoryStatus().holders());
    assertEquals(0, database.memory().totalBytes());
    assertEquals(0, database.pageCacheStatus().outstandingPins());
    assertEquals(0, database.file().outstandingLeases());
    assertTrue(database.file().drainLeakReports().isEmpty());
  }

  @Test
  void aLeftoverCheckpointSidecarDoesNotBlockQueries() throws Exception {
    Path path = quietCopy();
    Path intent = Path.of(path + ".checkpoint.intent.lock");
    Files.writeString(intent, "left by a crash");
    FileTime modified = Files.getLastModifiedTime(intent);
    try (Database database = Database.open(path);
        Connection connection = database.connect()) {
      assertEquals(120, rows(connection));
      assertEquals(120, rows(connection));
      assertFalse(database.file().isStale());
    }
    assertEquals("left by a crash", Files.readString(intent));
    assertEquals(modified, Files.getLastModifiedTime(intent));
  }
}
