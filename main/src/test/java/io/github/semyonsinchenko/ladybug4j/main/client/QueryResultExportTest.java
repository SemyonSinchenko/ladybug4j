package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The Java-side export of a {@link QueryResult} through {@link ArrowExport#exportStream}: the
 * export claim of a result, re-execution of one prepared statement, parity with the client-session
 * export, and rejected results that leave the address untouched.
 */
@Timeout(60)
class QueryResultExportTest {

  private static final String QUERY = "MATCH (p:Person) RETURN p.ID, p.firstName, p.ID > 100";

  private BufferAllocator consumer;
  private long exportAllocatorBaseline;
  private Database database;

  @BeforeEach
  void open() {
    consumer = new RootAllocator();
    exportAllocatorBaseline = ArrowCData.liveBlockBytes();
    database =
        Database.open(
            NativeFixtures.benchmarkDatabase(),
            TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
  }

  @AfterEach
  void everythingReleased() {
    database.close();
    consumer.close();
    assertEquals(exportAllocatorBaseline, ArrowCData.liveBlockBytes());
  }

  private long clientResultBytes() {
    return database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
  }

  private long clientHolders() {
    long holders = 0;
    for (MemoryStatus.HolderStatus holder : database.memoryStatus().holders()) {
      if (holder.pool() == MemoryPool.CLIENT_RESULTS) {
        holders++;
      }
    }
    return holders;
  }

  /**
   * The schema and the rows of {@code stream}, each row rendered as one string, sorted because
   * several workers produce the rows in no fixed order.
   */
  private record Read(Schema schema, List<String> rows) {}

  private Read readAll(ArrowArrayStream stream) throws IOException {
    try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
      VectorSchemaRoot root = reader.getVectorSchemaRoot();
      List<String> rows = new ArrayList<>();
      while (reader.loadNextBatch()) {
        for (int row = 0; row < root.getRowCount(); row++) {
          StringBuilder text = new StringBuilder();
          for (FieldVector vector : root.getFieldVectors()) {
            text.append(value(vector, row)).append('|');
          }
          rows.add(text.toString());
        }
      }
      rows.sort(null);
      return new Read(root.getSchema(), rows);
    }
  }

  private static Object value(FieldVector vector, int row) {
    if (vector.isNull(row)) {
      return null;
    }
    return switch (vector) {
      case LargeVarCharVector strings -> new String(strings.get(row), StandardCharsets.UTF_8);
      case BigIntVector longs -> longs.get(row);
      case BitVector bits -> bits.get(row) == 1;
      default -> throw new IllegalStateException("unexpected column " + vector);
    };
  }

  // The export claim of a result

  @Test
  void anUntouchedResultCanBeClaimedOnceAndUnclaimed() {
    try (Connection connection = database.connect();
        QueryResult result = connection.query(QUERY)) {
      result.claimExport();
      assertThrows(IllegalStateException.class, result::claimExport);
      result.unclaimExport();
      result.claimExport();
      result.unclaimExport();
    }
  }

  @Test
  void aClosedResultCannotBeClaimed() {
    try (Connection connection = database.connect()) {
      QueryResult result = connection.query(QUERY);
      result.close();
      IllegalStateException failure =
          assertThrows(IllegalStateException.class, result::claimExport);
      assertTrue(failure.getMessage().contains("closed"), failure.getMessage());
    }
  }

  @Test
  void aResultThatHandedOutABatchCannotBeClaimed() {
    try (Connection connection = database.connect();
        QueryResult result = connection.query(QUERY)) {
      try (ResultBatch batch = result.next()) {
        assertNotNull(batch);
      }
      IllegalStateException failure =
          assertThrows(IllegalStateException.class, result::claimExport);
      assertTrue(failure.getMessage().contains("batch"), failure.getMessage());
    }
  }

  // Java callers export a query result

  @Test
  void aReExecutedStatementIsExportedEachTime() throws IOException {
    List<List<String>> runs = new ArrayList<>();
    try (Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(QUERY);
      for (int run = 0; run < 3; run++) {
        try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
          QueryResult result = connection.execute(statement);
          ArrowExport.exportStream(result, database, stream.memoryAddress());
          runs.add(readAll(stream).rows());
        }
      }
    }
    assertTrue(runs.getFirst().size() > 1, "rows: " + runs.getFirst());
    assertEquals(runs.getFirst(), runs.get(1));
    assertEquals(runs.getFirst(), runs.get(2));
    assertEquals(0, ArrowExport.liveExportCount());
    assertEquals(0, clientResultBytes());
    assertEquals(0, clientHolders());
  }

  @Test
  void theJavaExportMatchesTheClientSessionExport() throws IOException {
    Read viaSession;
    long sessionInterop;
    long sessionCopied;
    try (ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      MemoryStatus before = database.memoryStatus();
      long handle = session.prepare(QUERY, 0);
      session.run(handle);
      session.exportStream(handle, stream.memoryAddress());
      viaSession = readAll(stream);
      session.closeResult(handle);
      MemoryStatus after = database.memoryStatus();
      sessionInterop = after.exportInteropCopyBytes() - before.exportInteropCopyBytes();
      sessionCopied = after.exportCopiedBytes() - before.exportCopiedBytes();
    }
    Read viaJava;
    long javaInterop;
    long javaCopied;
    try (Connection connection = database.connect();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      MemoryStatus before = database.memoryStatus();
      QueryResult result = connection.execute(connection.prepare(QUERY));
      ArrowExport.exportStream(result, database, stream.memoryAddress());
      viaJava = readAll(stream);
      MemoryStatus after = database.memoryStatus();
      javaInterop = after.exportInteropCopyBytes() - before.exportInteropCopyBytes();
      javaCopied = after.exportCopiedBytes() - before.exportCopiedBytes();
    }
    assertEquals(viaSession.schema(), viaJava.schema());
    assertEquals(viaSession.rows(), viaJava.rows());
    assertTrue(sessionInterop > 0, "the BOOL column is an interop copy");
    assertEquals(sessionInterop, javaInterop);
    assertEquals(sessionCopied, javaCopied);
    assertEquals(0, ArrowExport.liveExportCount());
    assertEquals(0, clientResultBytes());
  }

  @Test
  void aResultThatHandedOutABatchFailsWithoutTouchingTheAddress() {
    try (Connection connection = database.connect();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        QueryResult result = connection.query(QUERY)) {
      ResultBatch first = result.next();
      assertNotNull(first);
      first.close();
      assertThrows(
          IllegalStateException.class,
          () -> ArrowExport.exportStream(result, database, stream.memoryAddress()));
      assertEquals(0, stream.snapshot().release, "the address is untouched");
      // The result is still the caller's to read and close.
      ResultBatch batch;
      while ((batch = result.next()) != null) {
        batch.close();
      }
    }
    assertEquals(0, ArrowExport.liveExportCount());
    assertEquals(0, clientResultBytes());
  }

  @Test
  void aSecondExportFailsAndLeavesTheFirstStreamIntact() throws IOException {
    List<String> expected;
    try (Connection connection = database.connect();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      QueryResult result = connection.query(QUERY);
      ArrowExport.exportStream(result, database, stream.memoryAddress());
      expected = readAll(stream).rows();
    }
    try (Connection connection = database.connect();
        ArrowArrayStream first = ArrowArrayStream.allocateNew(consumer);
        ArrowArrayStream second = ArrowArrayStream.allocateNew(consumer)) {
      QueryResult result = connection.query(QUERY);
      ArrowExport.exportStream(result, database, first.memoryAddress());
      assertThrows(
          IllegalStateException.class,
          () -> ArrowExport.exportStream(result, database, second.memoryAddress()));
      assertEquals(0, second.snapshot().release, "the address is untouched");
      assertEquals(expected, readAll(first).rows());
    }
    assertEquals(0, ArrowExport.liveExportCount());
    assertEquals(0, clientResultBytes());
  }

  @Test
  void aClosedResultFailsWithoutTouchingTheAddress() {
    try (Connection connection = database.connect();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      QueryResult result = connection.query(QUERY);
      result.close();
      assertThrows(
          IllegalStateException.class,
          () -> ArrowExport.exportStream(result, database, stream.memoryAddress()));
      assertEquals(0, stream.snapshot().release, "the address is untouched");
    }
  }
}
