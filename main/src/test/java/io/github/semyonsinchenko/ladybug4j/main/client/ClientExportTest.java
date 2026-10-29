package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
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
    exportAllocatorBaseline = ArrowExport.allocator().getAllocatedMemory();
  }

  @AfterEach
  void everythingReleased() {
    // Throws if a consumer structure was not released.
    consumer.close();
    assertEquals(exportAllocatorBaseline, ArrowExport.allocator().getAllocatedMemory());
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
        QueryResult result = connection.query(BULK_QUERY)) {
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

  // Exporting (task 4.1)

  @Test
  void aSucceededHandleExportsItsRowsOnce() throws IOException {
    try (Database database = open(TestDatabases.benchmark());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        ArrowArrayStream second = ArrowArrayStream.allocateNew(consumer)) {
      List<Long> expectedIds = new ArrayList<>();
      List<String> expectedNames = new ArrayList<>();
      try (Connection connection = database.connect();
          QueryResult expected = connection.query(FILTER_QUERY)) {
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
      session.exportStream(handle, stream.memoryAddress());
      fails(
          ClientErrorCodes.INVALID_STATE,
          () -> session.exportStream(handle, second.memoryAddress()));
      fails(ClientErrorCodes.INVALID_STATE, () -> session.profile(handle, second.memoryAddress()));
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
      }
      session.closeResult(handle);
      session.closeResult(prepared);
      assertEquals(List.of(), clientHolders(database));
      assertEquals(0, clientResultBytes(database));
    }
  }

  @Test
  @Timeout(120)
  void aRunningHandleCannotBeExported() throws Exception {
    try (Database database = open(TestDatabases.bulk());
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
                TestDatabases.benchmark(),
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
    try (Database database = open(TestDatabases.benchmark());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long expectedRows;
      long expectedSum = 0;
      try (Connection connection = database.connect();
          QueryResult expected = connection.query(FACTORIZED_QUERY)) {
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
      Path dump = Files.createTempFile("ladybug4j-export", ".jfr");
      try {
        try (Recording recording = new Recording()) {
          recording.enable("ladybug4j.Query");
          recording.start();
          handle = run(session, FACTORIZED_QUERY);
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
      MemoryStatus before = database.memoryStatus();
      session.exportStream(handle, stream.memoryAddress());
      long[] read = readAll(stream);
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
    try (Database database = open(TestDatabases.bulk());
        ClientSession session = ClientSession.over(database);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long sum = bulkSum(database);
      long handle = run(session, BULK_QUERY);
      long held = clientResultBytes(database);
      session.exportStream(handle, stream.memoryAddress());
      session.closeResult(handle);
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.run(handle));
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.cancel(handle));
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.exportStream(handle, 1));
      assertEquals(held, clientResultBytes(database), "the stream keeps the result's bytes");
      long[] read = readAll(stream);
      assertEquals(BULK_ROWS, read[0]);
      assertEquals(sum, read[1]);
      assertEquals(0, clientResultBytes(database));
      assertEquals(List.of(), clientHolders(database));
    }
  }

  @Test
  void anOwnedDatabaseClosesWithoutALeakWhileAStreamIsLive() throws IOException {
    long sum;
    try (Database database = open(TestDatabases.bulk())) {
      sum = bulkSum(database);
    }
    ClientSession session = ClientSession.open(TestDatabases.bulk().toString());
    Database database = session.database();
    try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
      long handle = run(session, BULK_QUERY);
      session.exportStream(handle, stream.memoryAddress());
      session.close();
      assertTrue(database.memory().isClosed());
      assertNotEquals(0, clientResultBytes(database));
      long[] read = readAll(stream);
      assertEquals(BULK_ROWS, read[0]);
      assertEquals(sum, read[1]);
    }
    assertEquals(0, clientResultBytes(database), "the late release returned the bytes");
    assertEquals(List.of(), clientHolders(database));
  }

  @Test
  void aBatchKeptAfterTheDatabaseClosedStaysReadable() throws IOException {
    Database database = open(TestDatabases.bulk());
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

  // Cancellation (task 4.2)

  @Test
  @Timeout(60)
  void aCancelBetweenBatchesFailsTheNextRequestAndKeepsTheReadBatch() throws Exception {
    try (Database database = open(TestDatabases.bulk());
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
      assertEquals(0, clientResultBytes(database));
      assertEquals(List.of(), clientHolders(database));
    }
  }

  // Release stress (task 4.3)

  @Test
  @Timeout(120)
  void everyReleaseOrderReturnsTheBytesOnce() throws IOException {
    try (Database database = open(TestDatabases.bulk());
        ClientSession session = ClientSession.over(database)) {
      int[][] orders = null;
      for (int iteration = 0; orders == null || iteration < orders.length; iteration++) {
        long handle = run(session, BULK_QUERY);
        long held = clientResultBytes(database);
        try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer)) {
          session.exportStream(handle, stream.memoryAddress());
          List<ArrowArray> arrays = arrays(stream);
          if (orders == null) {
            assertTrue(arrays.size() >= 3, "at least three batches: " + arrays.size());
            orders = permutations(arrays.size() + 1);
          }
          int[] order = orders[iteration];
          for (int step = 0; step < order.length; step++) {
            assertEquals(held, clientResultBytes(database), "bytes held until the last release");
            if (order[step] == arrays.size()) {
              stream.release();
              assertEquals(0, stream.snapshot().release, "a released stream is marked released");
            } else {
              release(arrays.get(order[step]));
            }
          }
        }
        assertEquals(0, clientResultBytes(database), "order " + iteration);
        session.closeResult(handle);
      }
      assertEquals(List.of(), clientHolders(database));
    }
  }

  private static int[][] permutations(int n) {
    List<int[]> out = new ArrayList<>();
    permute(new int[n], new boolean[n], 0, out);
    return out.toArray(int[][]::new);
  }

  private static void permute(int[] prefix, boolean[] used, int depth, List<int[]> out) {
    if (depth == prefix.length) {
      out.add(prefix.clone());
      return;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (!used[i]) {
        used[i] = true;
        prefix[depth] = i;
        permute(prefix, used, depth + 1, out);
        used[i] = false;
      }
    }
  }

  @Test
  @Timeout(120)
  void concurrentReleasesReturnTheBytesExactlyOnce() throws Exception {
    SplittableRandom random = new SplittableRandom(35);
    ExecutorService threads = Executors.newFixedThreadPool(4);
    try (Database database = open(TestDatabases.bulk());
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
    try (Database database = open(TestDatabases.bulk());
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
}
