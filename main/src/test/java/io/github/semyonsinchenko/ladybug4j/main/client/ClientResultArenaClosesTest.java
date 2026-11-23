package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.ArenaReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 135.20 "Shared-arena closes per execution bounded by plan and morsels", extended to client
 * results: a result stream's batches are slices of one result-stream region, so the shared arenas
 * the {@code CLIENT_RESULTS} lifetime of one execution opens and closes do not grow with its rows
 * or batches. A one-row lookup and a 100 000-row export with a string column, through the Arrow C
 * stream (whose importer releases every array, as pyarrow does) and through the Java result, close
 * exactly one result arena per execution at 1 and 4 workers, and no result buffer takes an arena of
 * its own. Before the change, each batch closed one arena per buffer group and string column plus
 * one per growth step: 1 for the lookup, 48 to 90 for the export (census of change 135.20).
 */
class ClientResultArenaClosesTest {

  private static final String LOOKUP = "MATCH (p:Person {id: 1000}) RETURN p.id, p.firstName";
  private static final String EXPORT = "MATCH (p:Person) RETURN p.id, p.firstName LIMIT 100000";
  private static final int WARMUP = 2;
  private static final int EXECUTIONS = 4;

  private static Path midScale() {
    return BinderFixtures.repositoryRoot().resolve("fixtures/native-v49/mid-scale/mid-scale-db");
  }

  @Test
  @Timeout(600)
  void resultArenaClosesPerExecutionDoNotGrowWithRows() throws IOException {
    for (int workers : new int[] {1, 4}) {
      try (Database database =
              Database.open(
                  midScale(), TestDatabases.options(workers, 2L << 30, Duration.ofSeconds(60)));
          ClientSession session = ClientSession.over(database);
          BufferAllocator consumer = new RootAllocator()) {
        long[] lookup = exportCloses(database, session, consumer, LOOKUP, 1);
        long[] export = exportCloses(database, session, consumer, EXPORT, 100_000);
        long[] javaExport = drainCloses(database, EXPORT, 100_000);
        String context = workers + " workers";
        assertEquals(1, lookup[0], context + ": lookup result arenas per execution");
        assertEquals(1, export[0], context + ": export result arenas per execution");
        assertEquals(1, javaExport[0], context + ": Java result arenas per execution");
        assertEquals(0, lookup[1] + export[1] + javaExport[1], context + ": owner arenas");
        assertEquals(0, database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
      }
    }
  }

  /**
   * Exports {@code query} through the Arrow C stream {@code EXECUTIONS} times after a warm-up and
   * returns the {@code CLIENT_RESULTS} arena closes per execution: {@code [region epochs, other]}.
   */
  private static long[] exportCloses(
      Database database,
      ClientSession session,
      BufferAllocator consumer,
      String query,
      long expectedRows)
      throws IOException {
    for (int i = 0; i < WARMUP; i++) {
      assertEquals(expectedRows, export(session, consumer, query));
    }
    List<MemoryStatus.ArenaCount> before = database.memoryStatus().arenas();
    for (int i = 0; i < EXECUTIONS; i++) {
      assertEquals(expectedRows, export(session, consumer, query));
    }
    return perExecution(before, database.memoryStatus().arenas());
  }

  private static long export(ClientSession session, BufferAllocator consumer, String query)
      throws IOException {
    long handle = session.prepare(query, 0);
    session.run(handle);
    long rows = 0;
    try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      session.exportStream(handle, stream.memoryAddress());
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        while (reader.loadNextBatch()) {
          rows += reader.getVectorSchemaRoot().getRowCount();
        }
      }
    }
    session.closeResult(handle);
    return rows;
  }

  private static long[] drainCloses(Database database, String query, long expectedRows) {
    try (Connection connection = database.connect()) {
      for (int i = 0; i < WARMUP; i++) {
        assertEquals(expectedRows, drain(connection, query));
      }
      List<MemoryStatus.ArenaCount> before = database.memoryStatus().arenas();
      for (int i = 0; i < EXECUTIONS; i++) {
        assertEquals(expectedRows, drain(connection, query));
      }
      return perExecution(before, database.memoryStatus().arenas());
    }
  }

  private static long drain(Connection connection, String query) {
    long rows = 0;
    try (QueryResult result = connection.query(query)) {
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        rows += batch.rowCount();
        batch.close();
      }
      assertTrue(result.awaitProductionEnded(Duration.ofSeconds(60).toNanos()));
    }
    return rows;
  }

  private static long[] perExecution(
      List<MemoryStatus.ArenaCount> before, List<MemoryStatus.ArenaCount> after) {
    long region = 0;
    long other = 0;
    for (MemoryStatus.ArenaCount count : after) {
      if (count.pool() != MemoryPool.CLIENT_RESULTS) {
        continue;
      }
      assertEquals(count.opened(), count.closed(), "every result arena closed: " + count);
      long closed = count.closed() - closedBefore(before, count);
      if (count.reason() == ArenaReason.RESULT_STREAM_REGION) {
        region += closed;
      } else {
        other += closed;
      }
    }
    assertEquals(0, region % EXECUTIONS, "region closes " + region);
    return new long[] {region / EXECUTIONS, other};
  }

  private static long closedBefore(
      List<MemoryStatus.ArenaCount> before, MemoryStatus.ArenaCount count) {
    for (MemoryStatus.ArenaCount earlier : before) {
      if (earlier.pool() == count.pool()
          && earlier.holderKind().equals(count.holderKind())
          && earlier.reason() == count.reason()
          && earlier.purpose() == count.purpose()) {
        return earlier.closed();
      }
    }
    return 0;
  }
}
