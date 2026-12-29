package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * The client session over committed fixture databases: handle validation, prepare, run, cancel from
 * other threads, close ordering, concurrent sessions, and the session tables. Every test that runs
 * a query checks that {@code CLIENT_RESULTS} drains to zero.
 */
class ClientSessionTest {

  private static final long MIB = 1L << 20;
  private static final String FILTER_QUERY =
      "MATCH (p:Person) WHERE p.firstName = 'First001' RETURN p.ID, p.lastName";
  private static final String BULK_QUERY = "MATCH (b:bulk) RETURN b.id";
  private static final int BULK_ROWS = 131_080;

  /** A non-zero address for calls that must fail before they touch it. */
  private static final long BOGUS_ADDRESS = 0xDEADBEEFL;

  private static Database benchmark() {
    return Database.open(
        NativeFixtures.benchmarkDatabase(),
        TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
  }

  private static Database bulk() {
    return Database.open(
        NativeFixtures.bulkDatabase(), TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
  }

  /** Exports a session table into a fresh consumer stream and imports it. */
  private static ClientTable table(LongConsumer export) {
    return ArrowStreams.table(export);
  }

  private static ClientException fails(String code, Executable call) {
    ClientException failure = assertThrows(ClientException.class, call);
    assertEquals(code, failure.code(), failure.getMessage());
    return failure;
  }

  private static long clientResultBytes(Database database) {
    return database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
  }

  private static List<String> resultHolders(Database database) {
    List<String> names = new ArrayList<>();
    for (MemoryStatus.HolderStatus holder : database.memoryStatus().holders()) {
      if (holder.pool() == MemoryPool.CLIENT_RESULTS) {
        names.add(holder.name());
      }
    }
    return names;
  }

  /** Waits until a query governor of {@code database} exists: an execution is admitted. */
  private static boolean awaitQueryHolder(Database database, Future<?> run) {
    while (!run.isDone()) {
      for (MemoryStatus.HolderStatus holder : database.memoryStatus().holders()) {
        if (holder.name().startsWith("query ")) {
          return true;
        }
      }
      Thread.onSpinWait();
    }
    return false;
  }

  /** The outcome of a run: null on success, else its client error. */
  private static CompletableFuture<ClientException> runAsync(ClientSession session, long handle) {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            session.run(handle);
            return null;
          } catch (ClientException failure) {
            return failure;
          }
        });
  }

  // Handles

  @Test
  void neverIssuedForeignAndStaleHandlesHaveDistinctCodes() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database);
        ClientSession other = ClientSession.over(database)) {
      long handle = session.prepare(FILTER_QUERY, 0);
      assertTrue(handle > 0);
      for (long invalid : new long[] {0, -1, Long.MIN_VALUE, handle + 1, handle + (1L << 39)}) {
        fails(ClientErrorCodes.INVALID_HANDLE, () -> session.run(invalid));
      }
      // A session ID that no session was issued is not foreign but never issued.
      fails(ClientErrorCodes.INVALID_HANDLE, () -> session.cancel((1L << 62) | 1));
      for (Consumer<Long> call :
          List.<Consumer<Long>>of(
              other::run,
              other::cancel,
              other::closeResult,
              h -> other.profile(h, BOGUS_ADDRESS))) {
        fails(ClientErrorCodes.FOREIGN_HANDLE, () -> call.accept(handle));
      }
      fails(ClientErrorCodes.FOREIGN_HANDLE, () -> other.exportStream(handle, BOGUS_ADDRESS));
      // A value naming another issued session is foreign even if that session never issued it.
      long otherHandle = other.prepare(FILTER_QUERY, 0);
      long forged = (otherHandle & ~((1L << 40) - 1)) | 999_999;
      fails(ClientErrorCodes.FOREIGN_HANDLE, () -> session.run(forged));
      other.closeResult(otherHandle);
      session.run(handle);
      assertEquals(11, profileOutputRows(session, handle));
      session.closeResult(handle);
      for (Consumer<Long> call :
          List.<Consumer<Long>>of(
              session::run,
              session::cancel,
              session::closeResult,
              h -> session.profile(h, BOGUS_ADDRESS))) {
        fails(ClientErrorCodes.STALE_HANDLE, () -> call.accept(handle));
      }
      fails(ClientErrorCodes.STALE_HANDLE, () -> session.exportStream(handle, BOGUS_ADDRESS));
      long next = session.prepare(FILTER_QUERY, 0);
      assertNotEquals(handle, next, "handles are never reused");
      session.closeResult(next);
      assertEquals(0, clientResultBytes(database));
    }
  }

  /**
   * Reads a streaming handle's result to its end through an export and releases it, so its profile
   * is complete; a handle that is not streaming is left as it is. Returns the rows read, or -1 when
   * the handle was not streaming.
   */
  private static long readToEnd(ClientSession session, long handle) {
    try (BufferAllocator allocator = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator)) {
      try {
        session.exportStream(handle, stream.memoryAddress());
      } catch (ClientException notStreaming) {
        assertEquals(ClientErrorCodes.INVALID_STATE, notStreaming.code());
        return -1;
      }
      long rows = 0;
      try (ArrowReader reader = Data.importArrayStream(allocator, stream)) {
        while (reader.loadNextBatch()) {
          rows += reader.getVectorSchemaRoot().getRowCount();
        }
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
      return rows;
    }
  }

  /** The output rows of the plan's last operator, once the handle's stream was read to its end. */
  private static long profileOutputRows(ClientSession session, long handle) {
    readToEnd(session, handle);
    ClientTable profile = table(a -> session.profile(handle, a));
    long maxOperator = -1;
    long rows = -1;
    for (int row = 0; row < profile.rowCount(); row++) {
      long operator = profile.column("operator").int64(row);
      if (profile.column("metric").string(row).equals("output_rows") && operator > maxOperator) {
        maxOperator = operator;
        rows = profile.column("value").int64(row);
      }
    }
    return rows;
  }

  // Prepare

  @Test
  void aPreparedHandleHoldsNoResultBytesAndFailedPreparesCreateNoHandle() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long first = session.prepare(FILTER_QUERY, 0);
      assertEquals(0, clientResultBytes(database));
      assertEquals(
          0, database.memoryStatus().pool(MemoryPool.EXECUTION).highWaterBytes(), "nothing ran");

      String query = "MATCH (p:Person) RETURN p.ID,";
      ClientException syntax = fails(ClientErrorCodes.PARSER, () -> session.prepare(query, 0));
      assertTrue(syntax.getMessage().startsWith("Parser exception: "), syntax.getMessage());
      assertTrue(syntax.spanStart() >= 0 && syntax.spanEnd() >= syntax.spanStart());
      assertTrue(syntax.spanEnd() <= query.codePointCount(0, query.length()));

      // A parameter set handle is resolved before parsing: even malformed text reports it.
      fails(ClientErrorCodes.INVALID_HANDLE, () -> session.prepare(FILTER_QUERY, 0xDEADBEEFL));
      fails(ClientErrorCodes.INVALID_HANDLE, () -> session.prepare("not cypher", 8));
      fails(ClientErrorCodes.BINDER, () -> session.prepare("MATCH (x:Nope) RETURN x", 0));
      fails(
          "LBJ-parser-unsupported-clauses",
          () -> session.prepare("MATCH (p:Person) SET p.ID = 1 RETURN p.ID", 0));

      assertEquals(1, session.openHandleCount(), "failed prepares leave no table entry");
      long second = session.prepare(FILTER_QUERY, 0);
      assertEquals(first + 1, second, "failed prepares consume no sequence number");
      session.closeResult(first);
      session.closeResult(second);
      assertEquals(0, session.openHandleCount());
    }
  }

  // Run

  @Test
  @Timeout(60)
  void aHandleRunsOnceAndHoldsItsResultUntilClosed() throws Exception {
    try (Database database = bulk();
        ClientSession session = ClientSession.over(database)) {
      long handle = session.prepare(BULK_QUERY, 0);
      session.run(handle);
      List<String> holders = resultHolders(database);
      assertEquals(1, holders.size(), holders.toString());
      assertTrue(holders.getFirst().startsWith("result "));
      assertTrue(clientResultBytes(database) > 0);
      fails(ClientErrorCodes.INVALID_STATE, () -> session.run(handle));
      assertEquals(holders, resultHolders(database), "the second run left the result as is");
      assertEquals(BULK_ROWS, readToEnd(session, handle), "the first run's stream is complete");
      assertEquals(BULK_ROWS, profileOutputRows(session, handle));

      // A second thread running a handle that is running or ran is rejected; the first run wins.
      long concurrent = session.prepare(BULK_QUERY, 0);
      CompletableFuture<ClientException> firstRun = runAsync(session, concurrent);
      CompletableFuture<ClientException> secondRun = runAsync(session, concurrent);
      ClientException first = firstRun.get(30, TimeUnit.SECONDS);
      ClientException second = secondRun.get(30, TimeUnit.SECONDS);
      assertTrue(first == null ^ second == null, "exactly one run executes");
      ClientException rejected = first == null ? second : first;
      assertEquals(ClientErrorCodes.INVALID_STATE, rejected.code());
      assertEquals(BULK_ROWS, profileOutputRows(session, concurrent));

      session.closeResult(handle);
      session.closeResult(concurrent);
      assertEquals(0, clientResultBytes(database));
      assertTrue(resultHolders(database).isEmpty());
    }
  }

  @Test
  @Timeout(60)
  void anExecutionFailureLeavesAFailedHandleWithoutBytes() {
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                TestDatabases.options(2, 256 * MIB, Duration.ofMillis(100)));
        ClientSession session = ClientSession.over(database)) {
      long handle = session.prepare(FILTER_QUERY, 0);
      MemoryManager.Holder hog = TestDatabases.fillBudget(database, MIB);
      try {
        fails(QueryExecutionException.MEMORY_LIMIT, () -> session.run(handle));
      } finally {
        TestDatabases.release(database, hog);
      }
      assertEquals(0, clientResultBytes(database));
      fails(ClientErrorCodes.INVALID_STATE, () -> session.run(handle));
      fails(ClientErrorCodes.INVALID_STATE, () -> session.profile(handle, BOGUS_ADDRESS));
      session.cancel(handle);
      assertEquals(1, session.openHandleCount(), "a failed handle still needs closing");
      session.closeResult(handle);
      assertEquals(0, session.openHandleCount());
    }
  }

  // Cancel

  @Test
  @Timeout(120)
  void aCancelDuringARunStopsItWithinTheJoinTimeout() throws Exception {
    try (Database database = bulk();
        ClientSession session = ClientSession.over(database)) {
      Duration joinTimeout = database.options().execution().joinTimeout();
      boolean cancelledDuringRun = false;
      for (int attempt = 0; attempt < 200 && !cancelledDuringRun; attempt++) {
        long handle = session.prepare(BULK_QUERY, 0);
        CompletableFuture<ClientException> outcome = runAsync(session, handle);
        boolean running = awaitQueryHolder(database, outcome);
        long cancelStart = System.nanoTime();
        session.cancel(handle);
        long cancelNanos = System.nanoTime() - cancelStart;
        ClientException failure = outcome.get(joinTimeout.toSeconds() + 10, TimeUnit.SECONDS);
        if (failure != null) {
          assertEquals(QueryExecutionException.CANCELLED, failure.code(), failure.getMessage());
          assertTrue(System.nanoTime() - cancelStart < joinTimeout.toNanos());
          assertTrue(cancelNanos < TimeUnit.SECONDS.toNanos(1), "cancel never waits for the run");
          fails(ClientErrorCodes.INVALID_STATE, () -> session.profile(handle, BOGUS_ADDRESS));
          cancelledDuringRun = running;
        }
        session.closeResult(handle);
        assertEquals(0, clientResultBytes(database));
      }
      assertTrue(cancelledDuringRun, "no cancel landed during a run");
    }
  }

  @Test
  void aCancelBeforeRunFailsTheRunWithoutRunningOperators() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long handle = session.prepare(FILTER_QUERY, 0);
      session.cancel(handle);
      session.cancel(handle);
      fails(QueryExecutionException.CANCELLED, () -> session.run(handle));
      fails(QueryExecutionException.CANCELLED, () -> session.run(handle));
      MemoryStatus status = database.memoryStatus();
      assertEquals(0, status.pool(MemoryPool.EXECUTION).highWaterBytes(), "no query was admitted");
      assertEquals(
          0, status.pool(MemoryPool.CLIENT_RESULTS).currentBytes(), "the tables were released");
      session.closeResult(handle);
    }
  }

  @Test
  @Timeout(120)
  void aCancelRacingTheStartOfARunIsNeverLost() throws Exception {
    SplittableRandom random = new SplittableRandom(0x34CA7CE1L);
    int cancelled = 0;
    try (Database database = bulk();
        ClientSession session = ClientSession.over(database)) {
      for (int iteration = 0; iteration < 150; iteration++) {
        long handle = session.prepare(BULK_QUERY, 0);
        CountDownLatch start = new CountDownLatch(1);
        int spins = random.nextInt(50_000);
        CompletableFuture<ClientException> outcome =
            CompletableFuture.supplyAsync(
                () -> {
                  start.countDown();
                  try {
                    session.run(handle);
                    return null;
                  } catch (ClientException failure) {
                    return failure;
                  }
                });
        assertTrue(start.await(10, TimeUnit.SECONDS));
        for (int spin = 0; spin < spins; spin++) {
          Thread.onSpinWait();
        }
        session.cancel(handle);
        ClientException failure = outcome.get(40, TimeUnit.SECONDS);
        if (failure == null) {
          // The run returned before the cancel took effect: its stream either completed, or the
          // cancel stopped it afterwards and the handle is cancelled.
          long rows = readToEnd(session, handle);
          if (rows != -1) {
            assertEquals(BULK_ROWS, rows);
            assertEquals(BULK_ROWS, profileOutputRows(session, handle));
          }
        } else {
          assertEquals(QueryExecutionException.CANCELLED, failure.code(), failure.getMessage());
          fails(ClientErrorCodes.INVALID_STATE, () -> session.profile(handle, BOGUS_ADDRESS));
          cancelled++;
        }
        session.closeResult(handle);
        assertEquals(0, clientResultBytes(database));
      }
    }
    assertTrue(cancelled > 0, "some cancels landed before the run ended");
  }

  @Test
  @Timeout(120)
  void aCloseRacingTheStartOfARunFailsItAsCancelled() throws Exception {
    SplittableRandom random = new SplittableRandom(0x34C105E5L);
    int cancelled = 0;
    try (Database database = bulk();
        ClientSession session = ClientSession.over(database)) {
      for (int iteration = 0; iteration < 150; iteration++) {
        long handle = session.prepare(BULK_QUERY, 0);
        CountDownLatch start = new CountDownLatch(1);
        int spins = random.nextInt(50_000);
        CompletableFuture<ClientException> outcome =
            CompletableFuture.supplyAsync(
                () -> {
                  start.countDown();
                  try {
                    session.run(handle);
                    return null;
                  } catch (ClientException failure) {
                    return failure;
                  }
                });
        assertTrue(start.await(10, TimeUnit.SECONDS));
        for (int spin = 0; spin < spins; spin++) {
          Thread.onSpinWait();
        }
        session.closeResult(handle);
        ClientException failure = outcome.get(40, TimeUnit.SECONDS);
        if (failure != null) {
          // A close before the run resolved or claimed the handle makes it stale; any later close,
          // including one before the claimed run entered execute, is a cancellation.
          if (!failure.code().equals(ClientErrorCodes.STALE_HANDLE)) {
            assertEquals(QueryExecutionException.CANCELLED, failure.code(), failure.getMessage());
            cancelled++;
          }
        }
        assertEquals(0, clientResultBytes(database));
      }
      assertTrue(resultHolders(database).isEmpty());
    }
    assertTrue(cancelled > 0, "some closes landed during a run");
  }

  @Test
  void aCancelAfterTheStreamEndedDoesNothing() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long handle = session.prepare(FILTER_QUERY, 0);
      session.run(handle);
      assertEquals(11, readToEnd(session, handle));
      session.cancel(handle);
      assertEquals(11, profileOutputRows(session, handle), "the profile stays readable");
      session.closeResult(handle);
      assertEquals(0, clientResultBytes(database));
    }
  }

  @Test
  @Timeout(60)
  void aCancelAfterProductionEndedFailsTheUnreadRestOfTheStream() throws Exception {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database);
        BufferAllocator allocator = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator)) {
      long handle = session.prepare(FILTER_QUERY, 0);
      session.run(handle);
      session.exportStream(handle, stream.memoryAddress());
      // The profile is readable only once production ended.
      while (true) {
        try {
          table(a -> session.profile(handle, a));
          break;
        } catch (ClientException running) {
          assertEquals(ClientErrorCodes.INVALID_STATE, running.code());
          Thread.sleep(5);
        }
      }
      session.cancel(handle);
      try (ArrowReader reader = Data.importArrayStream(allocator, stream)) {
        IOException failure = assertThrows(IOException.class, reader::loadNextBatch);
        assertTrue(
            String.valueOf(failure.getMessage()).contains(QueryExecutionException.CANCELLED),
            failure.getMessage());
      }
      session.closeResult(handle);
    }
  }

  // Close ordering

  @Test
  @Timeout(120)
  void aCloseWhileRunningCancelsTheRunAndReturnsAfterItStopped() throws Exception {
    try (Database database = bulk();
        ClientSession session = ClientSession.over(database)) {
      boolean closedDuringRun = false;
      for (int attempt = 0; attempt < 200 && !closedDuringRun; attempt++) {
        long handle = session.prepare(BULK_QUERY, 0);
        CompletableFuture<ClientException> outcome = runAsync(session, handle);
        boolean running = awaitQueryHolder(database, outcome);
        session.closeResult(handle);
        assertEquals(0, clientResultBytes(database), "no result bytes remain after the close");
        ClientException failure = outcome.get(40, TimeUnit.SECONDS);
        if (failure != null) {
          assertEquals(QueryExecutionException.CANCELLED, failure.code(), failure.getMessage());
          closedDuringRun = running;
        }
        fails(ClientErrorCodes.STALE_HANDLE, () -> session.run(handle));
      }
      assertTrue(closedDuringRun, "no close landed during a run");
      assertTrue(resultHolders(database).isEmpty());
    }
  }

  @Test
  @Timeout(120)
  void aSessionCloseCancelsAndClosesEveryHandle() throws Exception {
    try (Database database = bulk()) {
      boolean cancelledRun = false;
      for (int attempt = 0; attempt < 100 && !cancelledRun; attempt++) {
        ClientSession session = ClientSession.over(database);
        long prepared = session.prepare(BULK_QUERY, 0);
        long succeeded = session.prepare(BULK_QUERY, 0);
        session.run(succeeded);
        assertTrue(clientResultBytes(database) > 0);
        long running = session.prepare(BULK_QUERY, 0);
        CompletableFuture<ClientException> outcome = runAsync(session, running);
        boolean admitted = awaitQueryHolder(database, outcome);
        session.close();
        ClientException failure = outcome.get(40, TimeUnit.SECONDS);
        if (failure != null) {
          // A run that saw the closed session before it claimed the handle reports that instead.
          assertTrue(
              failure.code().equals(QueryExecutionException.CANCELLED)
                  || failure.code().equals(ClientErrorCodes.SESSION_CLOSED),
              failure.getMessage());
          cancelledRun = admitted && failure.code().equals(QueryExecutionException.CANCELLED);
        }
        assertEquals(0, session.openHandleCount());
        assertEquals(0, clientResultBytes(database), "the session's result holders are gone");
        assertTrue(resultHolders(database).isEmpty());
        for (long handle : new long[] {prepared, succeeded, running}) {
          fails(ClientErrorCodes.SESSION_CLOSED, () -> session.run(handle));
        }
      }
      assertTrue(cancelledRun, "no session close landed during a run");
    }
  }

  @Test
  void everyCallAfterCloseFailsWithSessionClosed() {
    try (Database database = benchmark()) {
      ClientSession session = ClientSession.over(database);
      long handle = session.prepare(FILTER_QUERY, 0);
      session.close();
      session.close();
      List<Executable> calls =
          List.of(
              () -> session.prepare(FILTER_QUERY, 0),
              () -> session.run(handle),
              () -> session.cancel(handle),
              () -> session.closeResult(handle),
              () -> session.exportStream(handle, BOGUS_ADDRESS),
              () -> session.catalog(BOGUS_ADDRESS),
              () -> session.completions("MATCH", 5, BOGUS_ADDRESS),
              () -> session.explain(FILTER_QUERY, 0, BOGUS_ADDRESS),
              () -> session.profile(handle, BOGUS_ADDRESS),
              () -> session.memoryStatus(BOGUS_ADDRESS),
              () -> session.run(0));
      for (Executable call : calls) {
        fails(ClientErrorCodes.SESSION_CLOSED, call);
      }
    }
  }

  @Test
  @Timeout(120)
  void aPrepareRacingSessionCloseLeavesNoHandleBehind() throws Exception {
    try (Database database = benchmark()) {
      racePrepareAgainstClose(200, () -> ClientSession.over(database));
      assertEquals(0, clientResultBytes(database));
    }
  }

  @Test
  @Timeout(120)
  void aPrepareRacingTheCloseOfAnOwnedDatabaseLeavesNoHandleBehind() throws Exception {
    racePrepareAgainstClose(100, ClientSessionTest::ownedSession);
  }

  @Test
  @Timeout(120)
  void aPrepareThatEndsBeforeTheCloseReturnsAHandleTheCloseCloses() throws Exception {
    try (Database database = benchmark()) {
      forcePrepareAgainstClose(() -> ClientSession.over(database), null);
      assertEquals(0, clientResultBytes(database));
    }
    forcePrepareAgainstClose(ClientSessionTest::ownedSession, null);
  }

  @Test
  @Timeout(120)
  void aCloseDuringPlanningFailsThePrepareAsSessionClosed() throws Exception {
    try (Database database = benchmark()) {
      forcePrepareAgainstClose(
          () -> ClientSession.over(database), ClientSession.PrepareStep.PLANNING);
      assertEquals(0, clientResultBytes(database));
    }
    // The owned database closes under the preparation, whose failure is the close.
    forcePrepareAgainstClose(ClientSessionTest::ownedSession, ClientSession.PrepareStep.PLANNING);
  }

  @Test
  @Timeout(120)
  void aCloseAfterTheHandleIsRegisteredFailsThePrepareAsSessionClosed() throws Exception {
    try (Database database = benchmark()) {
      forcePrepareAgainstClose(
          () -> ClientSession.over(database), ClientSession.PrepareStep.REGISTERED);
      assertEquals(0, clientResultBytes(database));
    }
    forcePrepareAgainstClose(ClientSessionTest::ownedSession, ClientSession.PrepareStep.REGISTERED);
  }

  private static ClientSession ownedSession() {
    return ClientSession.open(
        NativeFixtures.benchmarkDatabase().toString(),
        DatabaseOptions.defaultMemoryBudgetBytes(),
        0,
        "ADAPTIVE",
        new String[0],
        new String[0],
        "",
        0L,
        false);
  }

  /**
   * One prepare and one session close in a forced order: with {@code closeAt} null the prepare
   * returns before the close starts; otherwise the preparing thread is held at {@code closeAt}
   * until the close returned. Asserts the outcome the order allows (main/client-session "Prepare
   * races close").
   */
  private static void forcePrepareAgainstClose(
      Supplier<ClientSession> sessions, ClientSession.PrepareStep closeAt) throws Exception {
    ClientSession session = sessions.get();
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch closed = new CountDownLatch(1);
    if (closeAt != null) {
      session.onPrepareStep(
          step -> {
            if (step == closeAt) {
              held.countDown();
              try {
                assertTrue(closed.await(30, TimeUnit.SECONDS), "the close returned");
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
            }
          });
    }
    CompletableFuture<Object> outcome =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return session.prepare(FILTER_QUERY, 0);
              } catch (ClientException failure) {
                return failure;
              }
            });
    if (closeAt == null) {
      assertTrue(outcome.get(30, TimeUnit.SECONDS) instanceof Long, "the prepare returned first");
    } else {
      assertTrue(held.await(30, TimeUnit.SECONDS), "the prepare reached " + closeAt);
    }
    try {
      session.close();
    } finally {
      closed.countDown();
    }
    Object result = outcome.get(30, TimeUnit.SECONDS);
    if (closeAt == null) {
      long handle = (Long) result;
      fails(ClientErrorCodes.SESSION_CLOSED, () -> session.run(handle));
    } else {
      ClientException failure = assertInstanceOf(ClientException.class, result);
      assertEquals(ClientErrorCodes.SESSION_CLOSED, failure.code(), failure.getMessage());
    }
    assertEquals(0, session.openHandleCount(), "no handle outlives the closed session");
    assertEquals(0, clientResultBytes(session.database()));
  }

  /**
   * Races one prepare against the session close, {@code iterations} times over fresh sessions, at
   * unforced interleavings: every outcome must be one the specification allows, the prepare failing
   * with session-closed or returning a handle the close already closed. The forced tests above
   * reach each outcome on every run.
   */
  private static void racePrepareAgainstClose(int iterations, Supplier<ClientSession> sessions)
      throws Exception {
    SplittableRandom random = new SplittableRandom(0x34C105EL);
    for (int iteration = 0; iteration < iterations; iteration++) {
      ClientSession session = sessions.get();
      CountDownLatch start = new CountDownLatch(1);
      int spins = random.nextInt(200_000);
      CompletableFuture<Object> outcome =
          CompletableFuture.supplyAsync(
              () -> {
                start.countDown();
                try {
                  return session.prepare(FILTER_QUERY, 0);
                } catch (ClientException failure) {
                  return failure;
                }
              });
      assertTrue(start.await(10, TimeUnit.SECONDS));
      for (int spin = 0; spin < spins; spin++) {
        Thread.onSpinWait();
      }
      session.close();
      Object result = outcome.get(30, TimeUnit.SECONDS);
      if (result instanceof ClientException failure) {
        assertEquals(ClientErrorCodes.SESSION_CLOSED, failure.code(), failure.getMessage());
      } else {
        long handle = (Long) result;
        fails(ClientErrorCodes.SESSION_CLOSED, () -> session.run(handle));
      }
      assertEquals(0, session.openHandleCount(), "no handle outlives the closed session");
      assertEquals(0, clientResultBytes(session.database()));
    }
  }

  @Test
  void anOwnedDatabaseClosesWithTheSession() {
    ClientSession session =
        ClientSession.open(
            NativeFixtures.benchmarkDatabase().toString(),
            DatabaseOptions.defaultMemoryBudgetBytes(),
            0,
            "ADAPTIVE",
            new String[0],
            new String[0],
            "",
            0L,
            false);
    Database database = session.database();
    long handle = session.prepare(FILTER_QUERY, 0);
    session.run(handle);
    assertTrue(clientResultBytes(database) > 0);
    session.close();
    assertThrows(IllegalStateException.class, database::connect);
    assertEquals(0, clientResultBytes(database), "results closed before the database");
  }

  @Test
  void aBorrowedDatabaseStaysOpen() {
    try (Database database = benchmark()) {
      ClientSession session = ClientSession.over(database);
      session.run(session.prepare(FILTER_QUERY, 0));
      session.close();
      assertEquals(0, clientResultBytes(database));
      try (Connection connection = database.connect();
          QueryResults.Rows result = QueryResults.materialize(connection.query(FILTER_QUERY));
          ClientSession next = ClientSession.over(database)) {
        assertEquals(11, result.rowCount());
        long handle = next.prepare(FILTER_QUERY, 0);
        next.run(handle);
        next.closeResult(handle);
      }
      assertEquals(0, clientResultBytes(database));
    }
  }

  @Test
  void openFailuresAreClientErrors(@TempDir Path directory) throws IOException {
    Path copy = directory.resolve("benchmark-small-db");
    Files.copy(NativeFixtures.benchmarkDatabase(), copy);
    Files.write(copy.resolveSibling("benchmark-small-db.wal"), new byte[] {7});
    fails(
        ClientErrorCodes.OPEN,
        () ->
            ClientSession.open(
                copy.toString(),
                DatabaseOptions.defaultMemoryBudgetBytes(),
                0,
                "ADAPTIVE",
                new String[0],
                new String[0],
                "",
                0L,
                false));
    Path garbage = directory.resolve("garbage-db");
    Files.write(garbage, new byte[64 * 1024]);
    fails(
        ClientErrorCodes.OPEN,
        () ->
            ClientSession.open(
                garbage.toString(),
                DatabaseOptions.defaultMemoryBudgetBytes(),
                0,
                "ADAPTIVE",
                new String[0],
                new String[0],
                "",
                0L,
                false));
    fails(
        ClientErrorCodes.OPEN,
        () ->
            ClientSession.open(
                directory.resolve("missing").toString(),
                DatabaseOptions.defaultMemoryBudgetBytes(),
                0,
                "ADAPTIVE",
                new String[0],
                new String[0],
                "",
                0L,
                false));
    fails(
        ClientErrorCodes.INVALID_ARGUMENT,
        () ->
            ClientSession.open(
                null,
                DatabaseOptions.defaultMemoryBudgetBytes(),
                0,
                "ADAPTIVE",
                new String[0],
                new String[0],
                "",
                0L,
                false));
    fails(ClientErrorCodes.INVALID_ARGUMENT, () -> ClientSession.over(null));
  }

  @Test
  @Timeout(60)
  void aStaleDatabaseSurfacesTheChangeAndClosesCleanly(@TempDir Path directory) throws IOException {
    Path copy = directory.resolve("benchmark-small-db");
    Files.copy(NativeFixtures.benchmarkDatabase(), copy);
    Files.setLastModifiedTime(
        copy,
        java.nio.file.attribute.FileTime.fromMillis(
            System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1) - 7));
    Database database =
        Database.open(copy, TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
    try (ClientSession session = ClientSession.over(database)) {
      long first = session.prepare(FILTER_QUERY, 0);
      session.run(first);
      session.closeResult(first);
      // Rewrite one non-header page in place with its own bytes, as a checkpoint would.
      try (java.nio.channels.FileChannel channel =
          java.nio.channels.FileChannel.open(
              copy,
              java.nio.file.StandardOpenOption.READ,
              java.nio.file.StandardOpenOption.WRITE)) {
        java.nio.ByteBuffer page = java.nio.ByteBuffer.allocate(4096);
        channel.read(page, 4096);
        page.flip();
        channel.write(page, 4096);
      }
      // The statement's statistics are cached, so the change surfaces at snapshot acquisition.
      long handle = session.prepare(FILTER_QUERY, 0);
      ClientException changed =
          fails(DatabaseChangedException.DIAGNOSTIC, () -> session.run(handle));
      assertTrue(changed.getMessage().contains("modified time"), changed.getMessage());
      session.closeResult(handle);
      fails(
          DatabaseChangedException.DIAGNOSTIC,
          () -> session.run(session.prepare("MATCH (t:Tag) RETURN t.name", 0)));
      assertEquals(0, clientResultBytes(database));
    }
    database.close();
    assertEquals(List.of(), database.memoryStatus().holders());
    assertEquals(0, database.memory().totalBytes());
    assertEquals(0, database.pageCacheStatus().outstandingPins());
    Path target = copy.toRealPath();
    try (java.util.stream.Stream<Path> fds = Files.list(Path.of("/proc/self/fd"))) {
      for (Path fd : fds.toList()) {
        try {
          assertNotEquals(target, Files.readSymbolicLink(fd), "the data file handle was closed");
        } catch (IOException vanished) {
          // A descriptor closed while listing.
        }
      }
    }
  }

  // Concurrent sessions

  @Test
  @Timeout(180)
  void concurrentSessionsNeverResolveEachOthersHandles() throws Exception {
    int sessions = 4;
    Database database = bulk();
    ExecutorService threads = Executors.newFixedThreadPool(sessions);
    try {
      List<ClientSession> all = new ArrayList<>();
      for (int i = 0; i < sessions; i++) {
        all.add(ClientSession.over(database));
      }
      List<Future<Integer>> workers = new ArrayList<>();
      for (int i = 0; i < sessions; i++) {
        ClientSession own = all.get(i);
        ClientSession neighbour = all.get((i + 1) % sessions);
        SplittableRandom random = new SplittableRandom(0x34C0 + i);
        workers.add(
            threads.submit(
                () -> {
                  int cancels = 0;
                  for (int round = 0; round < 12; round++) {
                    long handle = own.prepare(BULK_QUERY, 0);
                    fails(ClientErrorCodes.FOREIGN_HANDLE, () -> neighbour.run(handle));
                    fails(ClientErrorCodes.FOREIGN_HANDLE, () -> neighbour.closeResult(handle));
                    if (random.nextBoolean()) {
                      own.cancel(handle);
                      fails(QueryExecutionException.CANCELLED, () -> own.run(handle));
                      cancels++;
                    } else {
                      own.run(handle);
                      assertEquals(BULK_ROWS, profileOutputRows(own, handle));
                    }
                    own.closeResult(handle);
                  }
                  return cancels;
                }));
      }
      for (Future<Integer> worker : workers) {
        worker.get(150, TimeUnit.SECONDS);
      }
      for (ClientSession session : all) {
        assertEquals(0, session.openHandleCount());
        session.close();
      }
      assertTrue(resultHolders(database).isEmpty());
    } finally {
      threads.shutdownNow();
      assertTrue(threads.awaitTermination(30, TimeUnit.SECONDS));
      database.close();
    }
  }

  // Tables

  @Test
  void theCatalogTableListsThePrimaryKeyWithItsIndexMode() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      ClientTable catalog = table(session::catalog);
      List<String> names = new ArrayList<>();
      for (ClientTable.Column column : catalog.columns()) {
        names.add(column.name() + " " + column.type());
      }
      assertEquals(
          List.of(
              "table STRING",
              "kind STRING",
              "property STRING",
              "type STRING",
              "support STRING",
              "primary_key BOOL",
              "index_mode STRING"),
          names);
      CatalogEntry person = database.catalog().catalog().tableByName("Person");
      String primaryKey = ((CatalogEntry.NodeTablePayload) person.payload()).primaryKeyName();
      IndexDescriptor index = null;
      for (IndexDescriptor descriptor : database.indexDescriptors(person.oid().value())) {
        if (descriptor.primary()) {
          index = descriptor;
        }
      }
      int primaryRows = 0;
      Set<String> kinds = new HashSet<>();
      for (int row = 0; row < catalog.rowCount(); row++) {
        kinds.add(catalog.column("kind").string(row));
        boolean isPrimary = catalog.column("primary_key").bool(row);
        if (catalog.column("table").string(row).equals("Person") && isPrimary) {
          primaryRows++;
          assertEquals(primaryKey, catalog.column("property").string(row));
          assertEquals("NODE", catalog.column("kind").string(row));
          assertEquals(index.effectiveMode().name(), catalog.column("index_mode").string(row));
        }
        if (catalog.column("kind").string(row).equals("REL")) {
          assertFalse(isPrimary);
        }
      }
      assertEquals(1, primaryRows);
      assertEquals(Set.of("NODE", "REL"), kinds);
      assertEquals(catalog, table(session::catalog), "the catalog table is deterministic");
    }
  }

  @Test
  void explainReturnsThePreparedExplanationWithoutExecuting() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database);
        Connection connection = database.connect()) {
      // The first preparation compiles the stages; later ones report a stage-cache hit.
      table(a -> session.explain(FILTER_QUERY, 1, a));
      PreparedStatement statement = connection.prepare(FILTER_QUERY);
      assertEquals(
          statement.explain(), joined(table(a -> session.explain(FILTER_QUERY, 0, a)), false));
      assertEquals(
          withoutTimes(statement.explainCodegen()),
          joined(table(a -> session.explain(FILTER_QUERY, 1, a)), true));
      MemoryStatus status = database.memoryStatus();
      assertEquals(0, status.pool(MemoryPool.EXECUTION).highWaterBytes(), "nothing executed");
      assertEquals(
          0, status.pool(MemoryPool.CLIENT_RESULTS).currentBytes(), "the tables were released");
      fails(
          ClientErrorCodes.INVALID_ARGUMENT, () -> session.explain(FILTER_QUERY, 2, BOGUS_ADDRESS));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT,
          () -> session.explain(FILTER_QUERY, -1, BOGUS_ADDRESS));
      fails(ClientErrorCodes.PARSER, () -> session.explain("MATCH (", 0, BOGUS_ADDRESS));
    }
  }

  /** The {@code line} rows joined back; with {@code dropTimes}, without the timing lines. */
  private static String joined(ClientTable table, boolean dropTimes) {
    StringBuilder text = new StringBuilder();
    ClientTable.Column lines = table.column("line");
    for (int row = 0; row < table.rowCount(); row++) {
      if (!(dropTimes && lines.string(row).trim().startsWith("time"))) {
        text.append(lines.string(row)).append('\n');
      }
    }
    return text.toString();
  }

  private static String withoutTimes(String text) {
    StringBuilder kept = new StringBuilder();
    for (String line : text.split("\n")) {
      if (!line.trim().startsWith("time")) {
        kept.append(line).append('\n');
      }
    }
    return kept.toString();
  }

  @Test
  void theProfileHasEveryPlanOperatorAfterSuccessOnly() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database);
        Connection connection = database.connect()) {
      long handle = session.prepare(FILTER_QUERY, 0);
      fails(ClientErrorCodes.INVALID_STATE, () -> session.profile(handle, BOGUS_ADDRESS));
      session.run(handle);
      readToEnd(session, handle);
      ClientTable profile = table(a -> session.profile(handle, a));
      Set<Long> withRowMetric = new HashSet<>();
      for (int row = 0; row < profile.rowCount(); row++) {
        if (profile.column("metric").string(row).equals("output_rows")) {
          withRowMetric.add(profile.column("operator").int64(row));
          assertTrue(profile.column("operator_name").string(row) != null);
        }
        if (profile.column("operator").int64(row) == -1) {
          assertNull(profile.column("operator_name").string(row));
        }
      }
      Set<Long> operators = new HashSet<>();
      for (Pipeline pipeline : connection.prepare(FILTER_QUERY).plan().pipelines()) {
        for (PhysicalOperator operator : pipeline.operators()) {
          operators.add((long) operator.id());
        }
      }
      assertEquals(operators, withRowMetric);
      session.closeResult(handle);
    }
  }

  @Test
  void theMemoryStatusListsAnOpenResultHolder() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long handle = session.prepare(FILTER_QUERY, 0);
      session.run(handle);
      ClientTable status = table(session::memoryStatus);
      long held = clientResultBytes(database);
      int holders = 0;
      Set<String> sections = new HashSet<>();
      List<String> budgetMetrics = new ArrayList<>();
      for (int row = 0; row < status.rowCount(); row++) {
        String section = status.column("section").string(row);
        sections.add(section);
        if (section.equals("HOLDER")
            && "CLIENT_RESULTS".equals(status.column("pool").string(row))) {
          holders++;
          assertTrue(status.column("name").string(row).startsWith("result "));
          assertEquals("bytes", status.column("metric").string(row));
          assertEquals(held, status.column("value").int64(row));
        }
        if (section.equals("BUDGET")) {
          assertNull(status.column("pool").string(row));
          budgetMetrics.add(status.column("metric").string(row));
        }
      }
      assertTrue(
          budgetMetrics.containsAll(List.of("export_interop_copy_bytes", "export_copied_bytes")),
          budgetMetrics.toString());
      assertEquals(1, holders);
      assertEquals(Set.of("BUDGET", "POOL", "HOLDER", "SPILL"), sections);
      session.closeResult(handle);
      assertEquals(0, clientResultBytes(database));
    }
  }

  @Test
  void sessionTablesRejectAZeroAddressAndReturnTheirBytesOnRelease() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      long handle = session.prepare(FILTER_QUERY, 0);
      fails(ClientErrorCodes.INVALID_ARGUMENT, () -> session.catalog(0));
      fails(ClientErrorCodes.INVALID_ARGUMENT, () -> session.completions("MATCH", 5, 0));
      fails(ClientErrorCodes.INVALID_ARGUMENT, () -> session.explain(FILTER_QUERY, 0, 0));
      fails(ClientErrorCodes.INVALID_ARGUMENT, () -> session.memoryStatus(0));
      fails(ClientErrorCodes.INVALID_ARGUMENT, () -> session.exportStream(handle, 0));
      assertEquals(
          0,
          database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).highWaterBytes(),
          "a zero address allocates nothing");
      session.run(handle);
      fails(ClientErrorCodes.INVALID_ARGUMENT, () -> session.profile(handle, 0));
      long held = clientResultBytes(database);
      table(session::catalog);
      table(a -> session.profile(handle, a));
      table(session::memoryStatus);
      assertEquals(held, clientResultBytes(database), "released tables return their bytes");
      assertEquals(
          List.of("result " + resultHolders(database).getFirst().substring(7)),
          resultHolders(database));
      assertTrue(
          database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).highWaterBytes() > held,
          "the tables were held in CLIENT_RESULTS");
      assertEquals(11, profileOutputRows(session, handle));
      session.closeResult(handle);
      assertEquals(0, clientResultBytes(database));
    }
  }

  /** The rows of a completion table as {@code "KIND candidate@start"}. */
  private static List<String> candidates(ClientTable table) {
    List<String> rows = new ArrayList<>();
    for (int row = 0; row < table.rowCount(); row++) {
      rows.add(
          table.column("kind").string(row)
              + " "
              + table.column("candidate").string(row)
              + "@"
              + table.column("replace_start").int64(row));
    }
    return rows;
  }

  @Test
  void completionsOfferGrammarKeywordsAndCatalogNames() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      assertEquals(
          List.of("KEYWORD RETURN@10"),
          candidates(table(a -> session.completions("MATCH (n) RET", 13, a))));
      assertEquals(
          List.of("LABEL Person@9"),
          candidates(table(a -> session.completions("MATCH (n:Per", 12, a))));
      assertEquals(
          List.of("LABEL Person@9"),
          candidates(table(a -> session.completions("match (n:pER", 12, a))),
          "the partial word matches case-insensitively");
      assertEquals(
          List.of("REL_TYPE studyAt@13"),
          candidates(table(a -> session.completions("MATCH (a)-[r:stu", 16, a))));
      List<String> properties =
          candidates(table(a -> session.completions("MATCH (p) WHERE p.first", 23, a)));
      assertEquals(List.of("PROPERTY firstName@18"), properties);
    }
  }

  @Test
  void completionsAreOrderedByKindThenName() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      String text = "MATCH (n) RETURN ";
      ClientTable table = table(a -> session.completions(text, text.length(), a));
      List<String> kindOrder = List.of("KEYWORD", "LABEL", "REL_TYPE", "PROPERTY");
      Set<String> kinds = new HashSet<>();
      for (int row = 1; row < table.rowCount(); row++) {
        String previousKind = table.column("kind").string(row - 1);
        String kind = table.column("kind").string(row);
        kinds.add(kind);
        int order = Integer.compare(kindOrder.indexOf(previousKind), kindOrder.indexOf(kind));
        assertTrue(order <= 0, previousKind + " after " + kind);
        if (order == 0) {
          assertTrue(
              String.CASE_INSENSITIVE_ORDER.compare(
                      table.column("candidate").string(row - 1),
                      table.column("candidate").string(row))
                  <= 0);
        }
        assertEquals(17, table.column("replace_start").int64(row));
      }
      assertEquals(Set.copyOf(kindOrder), kinds, "any identifier offers every catalog kind");
    }
  }

  @Test
  void completionsRejectACursorOutsideTheText() {
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      fails(
          ClientErrorCodes.INVALID_ARGUMENT, () -> session.completions("MATCH", -1, BOGUS_ADDRESS));
      fails(
          ClientErrorCodes.INVALID_ARGUMENT, () -> session.completions("MATCH", 6, BOGUS_ADDRESS));
      // Code points, not chars: one supplementary character is a single position.
      fails(ClientErrorCodes.INVALID_ARGUMENT, () -> session.completions("😀", 2, BOGUS_ADDRESS));
      table(a -> session.completions("😀", 1, a));
      ClientTable malformed = table(a -> session.completions("MATCH (n:)) WHERE", 17, a));
      assertEquals(
          List.of("candidate", "kind", "replace_start"),
          malformed.columns().stream().map(ClientTable.Column::name).toList());
    }
  }

  @Test
  void aQueryProjectingAnUnmappedTypeFailsAtPrepareWithoutAHandle() {
    try (Database database =
            Database.open(
                NativeFixtures.exactNumericDatabase(),
                TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
        ClientSession session = ClientSession.over(database)) {
      ClientException failure =
          fails(
              "LBJ-main-arrow-export-type", () -> session.prepare("MATCH (n:N) RETURN n.u_mix", 0));
      assertTrue(failure.getMessage().contains("UINT128"), failure.getMessage());
      assertEquals(0, session.openHandleCount(), "no handle was created");
    }
  }

  @Test
  void anInternalFailureIsLoggedWithItsStackTraceButNotReturnedWithIt() {
    java.util.logging.Logger logger =
        java.util.logging.Logger.getLogger(ClientErrors.class.getName());
    List<java.util.logging.LogRecord> records = new ArrayList<>();
    java.util.logging.Handler capture =
        new java.util.logging.Handler() {
          @Override
          public void publish(java.util.logging.LogRecord record) {
            synchronized (records) {
              records.add(record);
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(capture);
    try (Database database = benchmark();
        ClientSession session = ClientSession.over(database)) {
      // A borrowed database closed under the session fails the prepare unexpectedly.
      database.close();
      ClientException failure =
          fails(ClientErrorCodes.INTERNAL, () -> session.prepare("MATCH (n) RETURN n", 0));
      assertTrue(failure.getMessage().contains("java.lang.IllegalStateException"));
      assertFalse(failure.getMessage().contains("\tat "), failure.getMessage());
      synchronized (records) {
        assertEquals(1, records.size());
        java.util.logging.LogRecord record = records.getFirst();
        assertEquals(java.util.logging.Level.SEVERE, record.getLevel());
        assertTrue(record.getThrown() instanceof IllegalStateException, record.toString());
        assertTrue(record.getThrown().getStackTrace().length > 0);
        assertTrue(record.getMessage().contains(failure.getMessage()), record.getMessage());
      }
    } finally {
      logger.removeHandler(capture);
    }
  }
}
