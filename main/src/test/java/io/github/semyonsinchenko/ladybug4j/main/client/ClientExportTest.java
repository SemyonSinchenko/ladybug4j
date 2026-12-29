package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.CDataDictionaryProvider;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Exporting result handles through the client session over committed fixture databases: states,
 * cancellation of a live stream, and release in every order, from several threads, after the
 * handle, session, and database closed, and from a native thread the JVM never attached. Every test
 * checks that {@code CLIENT_RESULTS} drains and that the export allocator returns to its baseline.
 */
class ClientExportTest {

  private static final String FILTER_QUERY =
      "MATCH (p:Person) WHERE p.firstName = 'First001' RETURN p.ID, p.lastName";
  private static final String BULK_QUERY = "MATCH (b:bulk) RETURN b.id";
  private static final String FACTORIZED_QUERY =
      "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID";
  private static final int BULK_ROWS = 131_080;

  private BufferAllocator consumer;
  private long exportAllocatorBaseline;

  @BeforeEach
  void openConsumer() {
    consumer = new RootAllocator();
    exportAllocatorBaseline = ArrowCData.liveBlockBytes();
  }

  @AfterEach
  void everythingReleased() {
    // Throws if a consumer structure was not released.
    consumer.close();
    assertEquals(exportAllocatorBaseline, ArrowCData.liveBlockBytes());
  }

  private static Database open(java.nio.file.Path path) {
    return Database.open(path, TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
  }

  private static long clientResultBytes(Database database) {
    return database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
  }

  private static List<String> clientHolders(Database database) {
    List<String> names = new ArrayList<>();
    for (MemoryStatus.HolderStatus holder : database.memoryStatus().holders()) {
      if (holder.pool() == MemoryPool.CLIENT_RESULTS) {
        names.add(holder.name());
      }
    }
    return names;
  }

  private static ClientException fails(
      String code, org.junit.jupiter.api.function.Executable call) {
    ClientException failure = assertThrows(ClientException.class, call);
    assertEquals(code, failure.code(), failure.getMessage());
    return failure;
  }

  private static long run(ClientSession session, String query) {
    long handle = session.prepare(query, 0);
    session.run(handle);
    return handle;
  }

  /** The sum of {@code b.id} over the bulk table, from a direct execution. */
  private static long bulkSum(Database database) {
    try (Connection connection = database.connect();
        QueryResults.Rows result = QueryResults.materialize(connection.query(BULK_QUERY))) {
      long sum = 0;
      for (long row = 0; row < result.rowCount(); row++) {
        sum += result.getLong(row, 0);
      }
      return sum;
    }
  }

  /**
   * Reads every batch of {@code stream} with Arrow Java and returns the rows and the sum of column
   * 0.
   */
  private long[] readAll(ArrowArrayStream stream) throws IOException {
    try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
      long rows = 0;
      long sum = 0;
      while (reader.loadNextBatch()) {
        BigIntVector ids = (BigIntVector) reader.getVectorSchemaRoot().getVector(0);
        for (int i = 0; i < ids.getValueCount(); i++) {
          sum += ids.get(i);
        }
        rows += ids.getValueCount();
      }
      return new long[] {rows, sum};
    }
  }

  /** The metric values of a handle's profile, in table order. */
  private static List<Long> profileValues(ClientSession session, long handle) {
    ClientTable profile = ArrowStreams.table(a -> session.profile(handle, a));
    List<Long> values = new ArrayList<>();
    for (int row = 0; row < profile.rowCount(); row++) {
      values.add(profile.column("value").int64(row));
    }
    assertFalse(values.isEmpty());
    return values;
  }

  /** Every array of {@code stream}, unimported; the caller releases and closes them. */
  private List<ArrowArray> arrays(ArrowArrayStream stream) throws IOException {
    List<ArrowArray> arrays = new ArrayList<>();
    while (true) {
      ArrowArray array = ArrowArray.allocateNew(consumer);
      stream.getNext(array);
      if (array.snapshot().release == 0) {
        array.close();
        return arrays;
      }
      arrays.add(array);
    }
  }

  private static void release(ArrowArray array) {
    array.release();
    assertEquals(0, array.snapshot().release, "a released array is marked released");
    array.close();
  }

  /**
   * Scenario "Order kept across batches and workers": an ordered result of many batches, produced
   * with four workers, keeps its order over the concatenated batches of the Arrow C stream.
   */
  @Test
  @Timeout(120)
  void anOrderedResultKeepsItsOrderAcrossBatchesOfTheStream() throws IOException {
    try (Database database =
            Database.open(
                NativeFixtures.bulkDatabase(),
                TestDatabases.options(4, 1L << 30, Duration.ofSeconds(20)));
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long handle = run(session, "MATCH (b:bulk) RETURN b.id ORDER BY b.id DESC");
      session.exportStream(handle, stream.memoryAddress());
      long rows = 0;
      int batches = 0;
      long previous = Long.MAX_VALUE;
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        while (reader.loadNextBatch()) {
          BigIntVector ids = (BigIntVector) reader.getVectorSchemaRoot().getVector(0);
          for (int i = 0; i < ids.getValueCount(); i++) {
            long id = ids.get(i);
            assertTrue(id <= previous, "row " + (rows + i) + ": " + id + " after " + previous);
            previous = id;
          }
          rows += ids.getValueCount();
          batches++;
        }
      }
      assertEquals(BULK_ROWS, rows);
      assertTrue(batches > 1, "the result spans " + batches + " batches");
      session.closeResult(handle);
      assertEquals(0, clientResultBytes(database));
    }
  }

  // Exporting

  @Test
  void aSucceededHandleExportsItsRowsOnce() throws IOException {
    try (Database database = open(NativeFixtures.benchmarkDatabase());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        ArrowArrayStream second = ArrowArrayStream.allocateNew(consumer)) {
      List<Long> expectedIds = new ArrayList<>();
      List<String> expectedNames = new ArrayList<>();
      try (Connection connection = database.connect();
          QueryResults.Rows expected = QueryResults.materialize(connection.query(FILTER_QUERY))) {
        for (long row = 0; row < expected.rowCount(); row++) {
          expectedIds.add(expected.getLong(row, 0));
          expectedNames.add(expected.getString(row, 1));
        }
      }
      assertFalse(expectedIds.isEmpty());
      long prepared = session.prepare(FILTER_QUERY, 0);
      fails(
          ClientErrorCodes.INVALID_STATE,
          () -> session.exportStream(prepared, second.memoryAddress()));
      assertEquals(0, second.snapshot().release, "the address is untouched");
      long handle = run(session, FILTER_QUERY);
      long resultBytes = clientResultBytes(database);
      List<Long> profileBefore;
      session.exportStream(handle, stream.memoryAddress());
      fails(
          ClientErrorCodes.INVALID_STATE,
          () -> session.exportStream(handle, second.memoryAddress()));
      fails(ClientErrorCodes.INVALID_STATE, () -> session.run(handle));
      assertEquals(0, second.snapshot().release, "the address is untouched");
      assertTrue(clientHolders(database).stream().anyMatch(name -> name.startsWith("result ")));
      assertEquals(
          resultBytes, clientResultBytes(database), "INT64 and STRING need no export bytes");
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        List<String> names = new ArrayList<>();
        root.getSchema().getFields().forEach(field -> names.add(field.getName()));
        assertEquals(List.of("p.ID", "p.lastName"), names);
        List<Long> ids = new ArrayList<>();
        List<String> lastNames = new ArrayList<>();
        while (reader.loadNextBatch()) {
          BigIntVector idVector = (BigIntVector) root.getVector(0);
          LargeVarCharVector nameVector = (LargeVarCharVector) root.getVector(1);
          for (int i = 0; i < root.getRowCount(); i++) {
            ids.add(idVector.get(i));
            lastNames.add(new String(nameVector.get(i), StandardCharsets.UTF_8));
          }
        }
        assertEquals(expectedIds, ids);
        assertEquals(expectedNames, lastNames);
        // Cancelling after the last batch only fails later requests.
        session.cancel(handle);
        profileBefore = profileValues(session, handle);
      }
      assertEquals(profileBefore, profileValues(session, handle), "the profile survives release");
      session.closeResult(handle);
      session.closeResult(prepared);
      assertEquals(List.of(), clientHolders(database));
      assertEquals(0, clientResultBytes(database));
    }
  }

  @Test
  void int128ValuesRoundTripExactlyThroughTheImporter() throws IOException {
    String query =
        "RETURN 170141183460469231731687303715884105727 AS big,"
            + " -170141183460469231731687303715884105728 AS small, 9223372036854775808 AS mid";
    try (Database database = open(NativeFixtures.benchmarkDatabase());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      List<BigInteger> expected = new ArrayList<>();
      try (Connection connection = database.connect();
          QueryResults.Rows rows = QueryResults.materialize(connection.query(query))) {
        assertEquals(1, rows.rowCount());
        for (int c = 0; c < 3; c++) {
          assertEquals(LogicalTypeId.INT128, rows.columnType(c));
          expected.add(rows.getBigInteger(0, c));
        }
      }
      assertEquals(
          List.of(
              BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE),
              BigInteger.ONE.shiftLeft(127).negate(),
              BigInteger.ONE.shiftLeft(63)),
          expected);
      long handle = run(session, query);
      session.exportStream(handle, stream.memoryAddress());
      List<BigInteger> imported = new ArrayList<>();
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        while (reader.loadNextBatch()) {
          for (int c = 0; c < 3; c++) {
            DecimalVector column = (DecimalVector) root.getVector(c);
            assertEquals(38, column.getPrecision());
            assertEquals(0, column.getScale());
            for (int i = 0; i < root.getRowCount(); i++) {
              imported.add(column.getObject(i).toBigIntegerExact());
            }
          }
        }
      }
      assertEquals(expected, imported);
      session.closeResult(handle);
      assertEquals(0, clientResultBytes(database));
    }
  }

  @Test
  @Timeout(120)
  void aRunningHandleCannotBeExported() throws Exception {
    try (Database database = open(NativeFixtures.bulkDatabase());
        ClientSession session = ClientSession.over(database)) {
      ExecutorService runner = Executors.newSingleThreadExecutor();
      try {
        boolean rejectedWhileRunning = false;
        for (int attempt = 0; attempt < 50 && !rejectedWhileRunning; attempt++) {
          long handle = session.prepare(BULK_QUERY, 0);
          Future<?> run = runner.submit(() -> session.run(handle));
          try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
            boolean exported = false;
            // Spins until the run is seen running or has succeeded and the export went through.
            while (!exported && !rejectedWhileRunning) {
              try {
                session.exportStream(handle, stream.memoryAddress());
                exported = true;
              } catch (ClientException failure) {
                assertEquals(ClientErrorCodes.INVALID_STATE, failure.code(), failure.getMessage());
                assertEquals(0, stream.snapshot().release, "the address is untouched");
                rejectedWhileRunning = failure.getMessage().contains(" is RUNNING ");
              }
            }
            run.get(60, TimeUnit.SECONDS);
            if (exported) {
              assertEquals(BULK_ROWS, readAll(stream)[0]);
            }
          }
          session.closeResult(handle);
          assertEquals(0, clientResultBytes(database));
        }
        assertTrue(rejectedWhileRunning, "no export landed while a run was running");
      } finally {
        runner.shutdownNow();
        assertTrue(runner.awaitTermination(10, TimeUnit.SECONDS));
      }
    }
  }

  @Test
  void failedAndCancelledHandlesCannotBeExported() {
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                TestDatabases.options(2, 256L << 20, Duration.ofMillis(100)));
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long failed = session.prepare(FILTER_QUERY, 0);
      MemoryManager.Holder hog = TestDatabases.fillBudget(database, 1L << 20);
      try {
        fails(QueryExecutionException.MEMORY_LIMIT, () -> session.run(failed));
      } finally {
        TestDatabases.release(database, hog);
      }
      fails(
          ClientErrorCodes.INVALID_STATE,
          () -> session.exportStream(failed, stream.memoryAddress()));
      long cancelled = session.prepare(FILTER_QUERY, 0);
      session.cancel(cancelled);
      fails(
          ClientErrorCodes.INVALID_STATE,
          () -> session.exportStream(cancelled, stream.memoryAddress()));
      fails(QueryExecutionException.CANCELLED, () -> session.run(cancelled));
      fails(
          ClientErrorCodes.INVALID_STATE,
          () -> session.exportStream(cancelled, stream.memoryAddress()));
      assertEquals(0, stream.snapshot().release, "the address is untouched");
      session.closeResult(failed);
      session.closeResult(cancelled);
      assertEquals(0, clientResultBytes(database));
    }
  }

  // Copies

  @Test
  void anExportAddsNoCopyToAFlattenedFactorizedResult() throws IOException {
    try (Database database = open(NativeFixtures.benchmarkDatabase());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long expectedRows;
      long expectedSum = 0;
      try (Connection connection = database.connect();
          QueryResults.Rows expected =
              QueryResults.materialize(connection.query(FACTORIZED_QUERY))) {
        expectedRows = expected.rowCount();
        for (long row = 0; row < expectedRows; row++) {
          expectedSum += expected.getLong(row, 0);
        }
      }
      assertTrue(expectedRows > 0);
      try (Connection connection = database.connect()) {
        assertTrue(
            connection.prepare(FACTORIZED_QUERY).explain().contains("chunk 1 unflat"),
            "the collected pipeline carries an unflat chunk");
      }
      long handle;
      MemoryStatus before;
      long[] read;
      Path dump = Files.createTempFile("ladybug4j-export", ".jfr");
      try {
        try (Recording recording = new Recording()) {
          recording.enable("ladybug4j.Query");
          recording.start();
          handle = run(session, FACTORIZED_QUERY);
          before = database.memoryStatus();
          session.exportStream(handle, stream.memoryAddress());
          // The query event commits when production ends, once the stream was read.
          read = readAll(stream);
          recording.stop();
          recording.dump(dump);
        }
        List<RecordedEvent> events = new ArrayList<>();
        for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
          if (event.getEventType().getName().equals("ladybug4j.Query")) {
            events.add(event);
          }
        }
        assertEquals(1, events.size());
        assertTrue(
            events.getFirst().getLong("copiedResultBytes") > 0,
            "the collector flattened the factorized tuples as a counted result copy");
      } finally {
        Files.deleteIfExists(dump);
      }
      assertEquals(expectedRows, read[0]);
      assertEquals(expectedSum, read[1]);
      MemoryStatus after = database.memoryStatus();
      assertEquals(
          before.exportCopiedBytes(), after.exportCopiedBytes(), "the export added no copy");
      session.closeResult(handle);
      assertEquals(0, clientResultBytes(database));
    }
  }

  @Test
  void aClosedExportedHandleIsStaleAndItsStreamStaysComplete() throws IOException {
    try (Database database = open(NativeFixtures.bulkDatabase());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long sum = bulkSum(database);
      long handle = run(session, BULK_QUERY);
      session.exportStream(handle, stream.memoryAddress());
      session.closeResult(handle);
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.run(handle));
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.cancel(handle));
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.exportStream(handle, 1));
      assertTrue(clientResultBytes(database) > 0, "the stream keeps the result's batches");
      long[] read = readAll(stream);
      assertEquals(BULK_ROWS, read[0]);
      assertEquals(sum, read[1]);
      assertEquals(0, clientResultBytes(database));
      assertEquals(List.of(), clientHolders(database));
    }
  }

  @Test
  void anOwnedDatabaseClosesWithoutALeakWhileAStreamIsLive() throws IOException {
    // One worker: it parks on the full hand-off with batches left, so production is still live when
    // the session closes. With several workers the whole bulk result can be produced before the
    // close, and the stream then ends instead of being cancelled.
    ClientSession session =
        ClientSession.open(
            NativeFixtures.bulkDatabase().toString(),
            DatabaseOptions.defaultMemoryBudgetBytes(),
            1,
            "ADAPTIVE",
            new String[0],
            new String[0],
            "",
            0L,
            false);
    Database database = session.database();
    try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long handle = run(session, BULK_QUERY);
      session.exportStream(handle, stream.memoryAddress());
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        assertTrue(reader.loadNextBatch());
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        int rows = root.getRowCount();
        long before = ClientSession.liveExportCount();
        // The session's close cancels the unfinished stream and closes the owned database.
        session.close();
        assertTrue(database.memory().isClosed());
        assertNotEquals(0, clientResultBytes(database), "the imported batch keeps its bytes");
        assertEquals(before, ClientSession.liveExportCount(), "the export is still live");
        BigIntVector ids = (BigIntVector) root.getVector(0);
        long sum = 0;
        for (int i = 0; i < rows; i++) {
          sum += ids.get(i);
        }
        assertTrue(sum >= 0, "the imported batch stays readable");
        IOException cancelled = assertThrows(IOException.class, reader::loadNextBatch);
        assertTrue(
            String.valueOf(cancelled.getMessage()).contains(QueryExecutionException.CANCELLED),
            String.valueOf(cancelled.getMessage()));
      }
    }
    assertEquals(0, clientResultBytes(database), "the late release returned the bytes");
    assertEquals(List.of(), clientHolders(database));
  }

  @Test
  void aBatchKeptAfterTheDatabaseClosedStaysReadable() throws IOException {
    Database database = open(NativeFixtures.bulkDatabase());
    long sum = bulkSum(database);
    VectorSchemaRoot root;
    long rows = 0;
    long total = 0;
    try (ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        ArrowSchema schema = ArrowSchema.allocateNew(consumer);
        CDataDictionaryProvider provider = new CDataDictionaryProvider()) {
      long handle = run(session, BULK_QUERY);
      session.exportStream(handle, stream.memoryAddress());
      stream.getSchema(schema);
      Schema imported = Data.importSchema(consumer, schema, provider);
      List<ArrowArray> arrays = arrays(stream);
      stream.release();
      assertTrue(clientResultBytes(database) > 0, "the arrays hold the bytes");
      session.close();
      database.close();
      root = VectorSchemaRoot.create(imported, consumer);
      for (ArrowArray array : arrays) {
        Data.importIntoVectorSchemaRoot(consumer, array, root, provider);
        BigIntVector ids = (BigIntVector) root.getVector(0);
        for (int i = 0; i < root.getRowCount(); i++) {
          total += ids.get(i);
        }
        rows += root.getRowCount();
        array.close();
      }
      root.close();
    }
    assertEquals(BULK_ROWS, rows);
    assertEquals(sum, total);
    assertEquals(0, clientResultBytes(database));
  }

  // Cancellation

  @Test
  @Timeout(60)
  void aCancelBetweenBatchesFailsTheNextRequestAndKeepsTheReadBatch() throws Exception {
    try (Database database = open(NativeFixtures.bulkDatabase());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        ArrowSchema schema = ArrowSchema.allocateNew(consumer);
        CDataDictionaryProvider provider = new CDataDictionaryProvider()) {
      long handle = run(session, BULK_QUERY);
      session.exportStream(handle, stream.memoryAddress());
      stream.getSchema(schema);
      try (VectorSchemaRoot root =
          VectorSchemaRoot.create(Data.importSchema(consumer, schema, provider), consumer)) {
        try (ArrowArray first = ArrowArray.allocateNew(consumer)) {
          stream.getNext(first);
          Data.importIntoVectorSchemaRoot(consumer, first, root, provider);
        }
        int rows = root.getRowCount();
        assertTrue(rows > 0 && rows < BULK_ROWS, "a multi-batch export");
        CompletableFuture.runAsync(() -> session.cancel(handle)).get(10, TimeUnit.SECONDS);
        try (ArrowArray next = ArrowArray.allocateNew(consumer)) {
          IOException failure = assertThrows(IOException.class, () -> stream.getNext(next));
          // Arrow Java 19.0.0 behavior: the exporter returns get_next error code EIO (5) with the
          // reader exception's toString() as get_last_error, and the importer throws an
          // IOException of "[errno 5] CDataJniException{errno=5, message=<last error>}".
          String message = failure.getMessage();
          String prefix = "[errno 5] CDataJniException{errno=5, message=";
          assertTrue(message.startsWith(prefix), message);
          assertTrue(
              message
                  .substring(prefix.length())
                  .startsWith(QueryExecutionException.CANCELLED + ": "),
              "get_last_error starts with the diagnostic: " + message);
          assertEquals(0, next.snapshot().release, "a failed request hands out no array");
        }
        BigIntVector ids = (BigIntVector) root.getVector(0);
        long sum = 0;
        for (int i = 0; i < rows; i++) {
          sum += ids.get(i);
        }
        assertTrue(sum >= 0, "the batch already read stays readable");
        assertTrue(clientResultBytes(database) > 0);
      }
      stream.release();
      // The batch request fails once the consumer sees the cancellation, which may be before the
      // cancelled workers stopped; production returns the bytes of the batches it still holds
      // when it ends, and a release never waits for that.
      assertTrue(
          session.awaitProductionEnded(handle, TimeUnit.SECONDS.toNanos(20)),
          "production ends within the join timeout");
      assertEquals(0, clientResultBytes(database));
      assertEquals(List.of(), clientHolders(database));
    }
  }

  // Release stress

  @Test
  @Timeout(120)
  void everyReleaseOrderReturnsTheBytesOnce() throws IOException {
    SplittableRandom random = new SplittableRandom(0x5E1EA5EL);
    try (Database database = open(NativeFixtures.bulkDatabase());
        ClientSession session = ClientSession.over(database)) {
      for (int iteration = 0; iteration < 24; iteration++) {
        long handle = run(session, BULK_QUERY);
        try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
          session.exportStream(handle, stream.memoryAddress());
          List<ArrowArray> arrays = arrays(stream);
          assertTrue(arrays.size() >= 3, "at least three batches: " + arrays.size());
          List<Integer> order = new ArrayList<>();
          for (int i = 0; i <= arrays.size(); i++) {
            order.add(i);
          }
          for (int i = order.size() - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            order.set(i, order.set(j, order.get(i)));
          }
          long held = clientResultBytes(database);
          for (int step = 0; step < order.size(); step++) {
            assertEquals(1, clientHolders(database).size(), "the holder lives until the last");
            int next = order.get(step);
            if (next == arrays.size()) {
              stream.release();
              assertEquals(0, stream.snapshot().release, "a released stream is marked released");
            } else {
              release(arrays.get(next));
            }
            long now = clientResultBytes(database);
            assertTrue(now <= held, "a release never adds bytes");
            held = now;
          }
        }
        assertEquals(0, clientResultBytes(database), "iteration " + iteration);
        assertEquals(List.of(), clientHolders(database));
        session.closeResult(handle);
      }
    }
  }

  @Test
  @Timeout(120)
  void concurrentReleasesReturnTheBytesExactlyOnce() throws Exception {
    SplittableRandom random = new SplittableRandom(35);
    ExecutorService threads = Executors.newFixedThreadPool(4);
    try (Database database = open(NativeFixtures.bulkDatabase());
        ClientSession session = ClientSession.over(database)) {
      for (int iteration = 0; iteration < 20; iteration++) {
        long handle = run(session, BULK_QUERY);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        session.exportStream(handle, stream.memoryAddress());
        List<ArrowArray> arrays = arrays(stream);
        List<Runnable> releases = new ArrayList<>();
        for (ArrowArray array : arrays) {
          releases.add(() -> release(array));
        }
        releases.add(
            () -> {
              stream.release();
              stream.close();
            });
        for (int i = releases.size() - 1; i > 0; i--) {
          int j = random.nextInt(i + 1);
          releases.set(i, releases.set(j, releases.get(i)));
        }
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> done = new ArrayList<>();
        for (Runnable release : releases) {
          done.add(
              threads.submit(
                  () -> {
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    release.run();
                    return null;
                  }));
        }
        start.countDown();
        for (Future<?> future : done) {
          future.get(10, TimeUnit.SECONDS);
        }
        assertEquals(0, clientResultBytes(database), "iteration " + iteration);
        session.closeResult(handle);
      }
      assertEquals(List.of(), clientHolders(database));
      assertEquals(0, database.memory().releaseFailures());
    } finally {
      threads.shutdownNow();
      assertTrue(threads.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  @Timeout(60)
  void aNativeThreadReleasesAnArrayAndEndsDetached() throws Throwable {
    Linker linker = Linker.nativeLinker();
    SymbolLookup libc = linker.defaultLookup();
    MethodHandle create =
        linker.downcallHandle(
            libc.find("pthread_create").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
    MethodHandle timedJoin =
        linker.downcallHandle(
            libc.find("pthread_timedjoin_np").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
    java.lang.management.ThreadMXBean mx = ManagementFactory.getThreadMXBean();
    try (Database database = open(NativeFixtures.bulkDatabase());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        Arena arena = Arena.ofConfined()) {
      long handle = run(session, BULK_QUERY);
      session.exportStream(handle, stream.memoryAddress());
      List<ArrowArray> arrays = arrays(stream);
      stream.release();
      for (int i = 1; i < arrays.size(); i++) {
        release(arrays.get(i));
      }
      ArrowArray last = arrays.getFirst();
      // struct ArrowArray: five int64 fields, buffers, children, dictionary, then release at 64.
      MemorySegment struct = MemorySegment.ofAddress(last.memoryAddress()).reinterpret(80);
      MemorySegment releaseFunction = struct.get(ValueLayout.ADDRESS, 64);
      assertNotEquals(0, releaseFunction.address());
      int threadsBefore = mx.getThreadCount();
      MemorySegment thread = arena.allocate(ValueLayout.JAVA_LONG);
      // The start routine is the release callback: void (*)(struct ArrowArray*) is called like
      // void* (*)(void*) on x86-64 System V, and the thread's return value is ignored.
      int created = (int) create.invokeExact(thread, MemorySegment.NULL, releaseFunction, struct);
      assertEquals(0, created, "pthread_create");
      MemorySegment deadline = arena.allocate(16);
      long now = System.currentTimeMillis();
      deadline.set(ValueLayout.JAVA_LONG, 0, now / 1000 + 20);
      deadline.set(ValueLayout.JAVA_LONG, 8, (now % 1000) * 1_000_000);
      int joined =
          (int)
              timedJoin.invokeExact(
                  thread.get(ValueLayout.JAVA_LONG, 0), MemorySegment.NULL, deadline);
      assertEquals(0, joined, "pthread_timedjoin_np");
      assertEquals(0, last.snapshot().release, "the native thread released the array");
      last.close();
      assertEquals(0, clientResultBytes(database), "the native release returned the bytes");
      assertEquals(
          threadsBefore, mx.getThreadCount(), "the native thread did not stay attached to the JVM");
      session.closeResult(handle);
      assertEquals(0, database.memory().releaseFailures());
    }
  }

  // Live exports, stream errors, and the handle's execution

  @Test
  void theLiveExportCountFollowsTheStreamAndItsArrays() throws IOException {
    try (Database database = open(NativeFixtures.bulkDatabase());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long before = ClientSession.liveExportCount();
      long handle = run(session, BULK_QUERY);
      session.exportStream(handle, stream.memoryAddress());
      assertEquals(before + 1, ClientSession.liveExportCount(), "the stream");
      ArrowArray one = ArrowArray.allocateNew(consumer);
      ArrowArray two = ArrowArray.allocateNew(consumer);
      stream.getNext(one);
      stream.getNext(two);
      assertEquals(before + 3, ClientSession.liveExportCount(), "the stream and two arrays");
      stream.release();
      assertEquals(before + 2, ClientSession.liveExportCount(), "the arrays outlive the stream");
      release(one);
      assertEquals(before + 1, ClientSession.liveExportCount());
      release(two);
      assertEquals(before, ClientSession.liveExportCount(), "back to the earlier value");
      session.closeResult(handle);
    }
  }

  @Test
  @Timeout(60)
  void aCancelEndsABlockedBatchRequestWithTheCancellationDiagnostic() throws Exception {
    try (Database database = open(NativeFixtures.bulkDatabase());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long handle = run(session, BULK_QUERY);
      session.exportStream(handle, stream.memoryAddress());
      // Worker page loads block from now on, so the next batches are never produced.
      CountDownLatch unblock = new CountDownLatch(1);
      TestDatabases.pageCache(database).evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
      io.github.semyonsinchenko.ladybug4j.storage.PageLoadHooks.install(
          TestDatabases.pageCache(database),
          page -> {
            if (Thread.currentThread().getName().startsWith("ladybug4j-worker-")) {
              try {
                unblock.await(30, TimeUnit.SECONDS);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
            }
          });
      try {
        List<ArrowArray> taken = new ArrayList<>();
        CompletableFuture<IOException> waiting =
            CompletableFuture.supplyAsync(
                () -> {
                  while (true) {
                    ArrowArray array = ArrowArray.allocateNew(consumer);
                    try {
                      stream.getNext(array);
                    } catch (IOException failure) {
                      array.close();
                      return failure;
                    }
                    if (array.snapshot().release == 0) {
                      array.close();
                      return null;
                    }
                    taken.add(array);
                  }
                });
        // Let the request drain the queued batches and block on the stalled workers.
        Thread.sleep(200);
        long cancelledAt = System.nanoTime();
        session.cancel(handle);
        IOException failure = waiting.get(20, TimeUnit.SECONDS);
        assertTrue(
            System.nanoTime() - cancelledAt
                < database.options().execution().joinTimeout().toNanos());
        assertNotNull(failure, "the request ended with an error, not the end of the stream");
        assertTrue(
            failure.getMessage().contains("message=" + QueryExecutionException.CANCELLED),
            failure.getMessage());
        for (ArrowArray array : taken) {
          release(array);
        }
      } finally {
        unblock.countDown();
        io.github.semyonsinchenko.ladybug4j.storage.PageLoadHooks.clear(
            TestDatabases.pageCache(database));
      }
      stream.release();
      session.closeResult(handle);
    }
  }

  @Test
  void aBatchRequestAfterTheDatabaseClosedFailsWithTheCancellationDiagnostic() throws IOException {
    Database database = open(NativeFixtures.bulkDatabase());
    ClientSession session = ClientSession.over(database);
    try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long handle = run(session, BULK_QUERY);
      session.exportStream(handle, stream.memoryAddress());
      database.close();
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        IOException failure = assertThrows(IOException.class, reader::loadNextBatch);
        assertTrue(
            failure.getMessage().contains("message=" + QueryExecutionException.CANCELLED),
            failure.getMessage());
      }
    } finally {
      session.close();
    }
    assertEquals(0, clientResultBytes(database));
  }

  @Test
  void anExportedHandleDropsItsConnectionAndPlanAtTheStreamEnd() throws IOException {
    try (Database database = open(NativeFixtures.bulkDatabase());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long handle = run(session, BULK_QUERY);
      session.exportStream(handle, stream.memoryAddress());
      assertTrue(session.holdsExecution(handle), "production still runs");
      assertEquals(BULK_ROWS, readAll(stream)[0]);
      assertFalse(session.holdsExecution(handle), "the stream ended");
      assertEquals(1, session.openHandleCount(), "the handle stays open until closed");
      session.closeResult(handle);
    }
  }
}
