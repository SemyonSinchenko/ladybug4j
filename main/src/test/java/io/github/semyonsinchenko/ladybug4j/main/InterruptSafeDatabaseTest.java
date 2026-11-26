package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionTimeoutException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.storage.PageLoadHooks;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A database's shared file descriptor survives every way a query stops: query timeouts with workers
 * mid-read, interrupts of the calling thread while it reads pages, and close with a cancelled query
 * still reading. Cancellation never interrupts a worker, and the database opens its data file
 * exactly once. Each test runs over its own copy of the benchmark fixture so the descriptor count
 * in {@code /proc/self/fd} is not shared with other tests.
 */
class InterruptSafeDatabaseTest {

  /** Reads pages on the caller (shared-state construction) and on the workers. */
  private static final String QUERY =
      "MATCH (a:Person)-[s:studyAt]->(o:Organisation) RETURN a.ID, s.classYear";

  private static final String WORKER_PREFIX = "ladybug4j-worker-";

  @TempDir Path tempDir;

  private Path copyFixture() throws IOException {
    Path copy = tempDir.resolve("benchmark-small-db");
    Files.copy(NativeFixtures.benchmarkDatabase(), copy);
    return copy;
  }

  private static DatabaseOptions options(int threads, Duration queryTimeout, Duration join) {
    return DatabaseOptions.defaults()
        .withExecution(new ExecutionOptions(threads, queryTimeout, join));
  }

  private static List<String> rows(Connection connection) {
    return rows(connection.query(QUERY));
  }

  private static List<String> rows(QueryResult queryResult) {
    List<String> rows = new ArrayList<>();
    try (QueryResults.Rows result = QueryResults.materialize(queryResult)) {
      for (long row = 0; row < result.rowCount(); row++) {
        rows.add(result.getLong(row, 0) + "|" + result.getLong(row, 1));
      }
    }
    rows.sort(null);
    return rows;
  }

  private static List<String> freshRows(Path path) {
    try (Database database = Database.open(path);
        Connection connection = database.connect()) {
      return rows(connection);
    }
  }

  /** The descriptors of this process that point at {@code path}. */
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

  /** Sleeps on worker-thread page loads and records whether any worker was interrupted. */
  private static final class SlowWorkerLoads {
    final AtomicBoolean workerInterrupted = new AtomicBoolean();
    final CountDownLatch workerLoading = new CountDownLatch(1);
    final long sleepMillis;
    final BooleanSupplier release;

    /** Every worker page load stalls {@code sleepMillis}, ignoring interrupts. */
    SlowWorkerLoads(long sleepMillis) {
      this(sleepMillis, () -> true);
    }

    /**
     * Every worker page load stalls at least {@code sleepMillis} and until {@code release} holds,
     * at most 10 seconds, ignoring interrupts.
     */
    SlowWorkerLoads(long sleepMillis, BooleanSupplier release) {
      this.sleepMillis = sleepMillis;
      this.release = release;
    }

    void onLoad(int pageIdx) {
      if (!Thread.currentThread().getName().startsWith(WORKER_PREFIX)) {
        return;
      }
      workerLoading.countDown();
      long start = System.nanoTime();
      long until = start + TimeUnit.MILLISECONDS.toNanos(sleepMillis);
      long limit = start + TimeUnit.SECONDS.toNanos(10);
      while (System.nanoTime() < limit && (System.nanoTime() < until || !release.getAsBoolean())) {
        try {
          Thread.sleep(5);
        } catch (InterruptedException interrupted) {
          workerInterrupted.set(true);
        }
      }
    }
  }

  @Test
  @Timeout(60)
  void aTimedOutQueryWithWorkersMidReadLeavesTheDatabaseUsable() throws Exception {
    Path path = copyFixture();
    List<String> expected = freshRows(path);
    assertFalse(expected.isEmpty());
    try (Database database =
            Database.open(path, options(2, Duration.ofMillis(200), Duration.ofMillis(200)));
        Connection connection = database.connect()) {
      SlowWorkerLoads loads = new SlowWorkerLoads(500);
      PageLoadHooks.install(database.pageCache(), loads::onLoad);
      ExecutionTimeoutException timeout =
          assertThrows(ExecutionTimeoutException.class, () -> rows(connection));
      assertEquals(ExecutionTimeoutException.TIMED_OUT, timeout.diagnosticId());
      PageLoadHooks.clear(database.pageCache());
      // The abandoned workers stop at their next cancellation check; none is interrupted. Their
      // production then ends on its own and frees the connection's execution slot.
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (database.memoryStatus().holders().stream()
          .anyMatch(holder -> holder.name().startsWith("query "))) {
        assertTrue(System.nanoTime() < deadline, "the abandoned production never ended");
        Thread.sleep(5);
      }
      assertEquals(expected, rows(connection));
      assertFalse(loads.workerInterrupted.get(), "a timed-out worker was interrupted");
      assertEquals(0, database.pageCacheStatus().outstandingPins());
    }
  }

  @Test
  @Timeout(60)
  void aCallerInterruptedWhilePreparationReadsPagesFailsWithCancellationOrCompletes()
      throws IOException {
    assertCallerInterruptIsCancellation(false);
  }

  @Test
  @Timeout(60)
  void aCallerInterruptedWhileBuildingSharedStateFailsWithCancellationOrCompletes()
      throws IOException {
    assertCallerInterruptIsCancellation(true);
  }

  /**
   * Interrupts the calling thread while it reads pages. Without {@code prepareFirst} the interrupt
   * arrives from inside the caller's first page load, during the planner statistics of {@code
   * prepare}. With it, the statement is prepared beforehand, which leaves no page for the caller to
   * load later, so the interrupt is pending from the start of the execution and stays set through
   * shared-state construction while the workers read pages.
   */
  private void assertCallerInterruptIsCancellation(boolean prepareFirst) throws IOException {
    Path path = copyFixture();
    List<String> expected = freshRows(path);
    try (Database database = Database.open(path);
        Connection connection = database.connect()) {
      PreparedStatement statement = prepareFirst ? connection.prepare(QUERY) : null;
      Thread caller = Thread.currentThread();
      AtomicBoolean callerInterruptedInLoad = new AtomicBoolean();
      PageLoadHooks.install(
          database.pageCache(),
          page -> {
            if (Thread.currentThread() == caller) {
              callerInterruptedInLoad.set(true);
              caller.interrupt();
            }
          });
      List<String> rows = null;
      QueryExecutionException failure = null;
      boolean flagOnReturn;
      try {
        if (statement == null) {
          rows = rows(connection);
        } else {
          caller.interrupt();
          rows = rows(connection.execute(statement));
        }
      } catch (QueryExecutionException cancelled) {
        failure = cancelled;
      } finally {
        PageLoadHooks.clear(database.pageCache());
        flagOnReturn = Thread.interrupted();
      }
      assertTrue(
          prepareFirst || callerInterruptedInLoad.get(), "the caller read pages while preparing");
      assertTrue(flagOnReturn, "the caller's interrupt status is kept");
      if (failure != null) {
        assertEquals(QueryExecutionException.CANCELLED, failure.diagnosticId());
      } else {
        assertEquals(expected, rows);
      }
      assertEquals(expected, rows(connection));
    }
  }

  @Test
  @Timeout(60)
  void closingWithACancelledQueryStillReadingInterruptsNoWorker() throws Exception {
    Path path = copyFixture();
    Database database =
        Database.open(path, options(2, Duration.ofMinutes(1), Duration.ofSeconds(20)));
    List<String> descriptors = openDescriptors(path);
    assertEquals(1, descriptors.size(), "one descriptor while open: " + descriptors);
    // Workers stay in their page loads until close has cancelled the execution, so the query is
    // still reading when close cancels it, however the threads are scheduled; a worker released
    // only by close's start could otherwise finish or fail before the cancellation.
    Connection connection = database.connect();
    SlowWorkerLoads loads =
        new SlowWorkerLoads(
            0,
            () -> {
              ExecutionContext running = connection.runningExecution();
              return database.closeStarted() && running != null && running.isCancelled();
            });
    PageLoadHooks.install(database.pageCache(), loads::onLoad);
    CompletableFuture<Throwable> outcome =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                rows(connection);
                return null;
              } catch (Throwable t) {
                return t;
              }
            });
    assertTrue(loads.workerLoading.await(10, TimeUnit.SECONDS), "a worker reads a page");
    database.close();
    Throwable failure = outcome.get(20, TimeUnit.SECONDS);
    assertInstanceOf(QueryExecutionException.class, failure);
    assertEquals(
        QueryExecutionException.CANCELLED, ((QueryExecutionException) failure).diagnosticId());
    assertFalse(loads.workerInterrupted.get(), "close interrupted a worker");
    assertEquals(List.of(), openDescriptors(path), "close released the descriptor");
  }

  @Test
  @Timeout(60)
  void theDatabaseOpensItsDataFileExactlyOnce() throws Exception {
    Path path = copyFixture();
    List<String> expected = freshRows(path);
    assertEquals(List.of(), openDescriptors(path));
    try (Database database =
        Database.open(path, options(4, Duration.ofMinutes(1), Duration.ofSeconds(20)))) {
      List<String> descriptors = openDescriptors(path);
      assertEquals(1, descriptors.size(), "one descriptor after open: " + descriptors);
      List<CompletableFuture<List<String>>> queries = new ArrayList<>();
      List<Thread> callers = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        CompletableFuture<List<String>> result = new CompletableFuture<>();
        Thread caller =
            new Thread(
                () -> {
                  try (Connection connection = database.connect()) {
                    List<String> last = null;
                    for (int round = 0; round < 20; round++) {
                      try {
                        last = rows(connection);
                      } catch (QueryExecutionException cancelled) {
                        assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
                      }
                      Thread.interrupted();
                    }
                    result.complete(last);
                  } catch (Throwable t) {
                    result.completeExceptionally(t);
                  }
                });
        callers.add(caller);
        queries.add(result);
        caller.start();
      }
      while (callers.stream().anyMatch(Thread::isAlive)) {
        for (Thread caller : callers) {
          caller.interrupt();
        }
        assertEquals(descriptors, openDescriptors(path), "the descriptor was never reopened");
        Thread.sleep(2);
      }
      for (CompletableFuture<List<String>> query : queries) {
        List<String> last = query.get(30, TimeUnit.SECONDS);
        if (last != null) {
          assertEquals(expected, last);
        }
      }
      try (Connection connection = database.connect()) {
        assertEquals(expected, rows(connection));
      }
      assertEquals(descriptors, openDescriptors(path));
      // Fingerprint validations at open, snapshots, publications, and end-of-stream read the
      // header page through the one descriptor that never changed above.
      assertTrue(database.file().fingerprintHeaderReads() > 4, "validations read the header");
    }
    assertEquals(List.of(), openDescriptors(path), "closed exactly once at database close");
  }
}
