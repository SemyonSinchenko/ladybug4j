package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class QueryAdmissionTest {

  private static final Duration LONG_WAIT = Duration.ofSeconds(30);

  /** Many times the result hand-off, so an unread stream parks its workers and keeps its slot. */
  private static final String BULK_QUERY = "MATCH (b:bulk) RETURN b.id";

  @Test
  void withoutALimitEveryExecutionIsAdmittedAtOnceAndCounted() {
    QueryAdmission admission = new QueryAdmission(0, 0, LONG_WAIT);
    admission.acquire(new QueryAdmission.Waiter());
    admission.acquire(new QueryAdmission.Waiter());
    assertEquals(new QueryAdmission.Status(0, 2, 0, 2, 0, 0), admission.status());
    admission.release();
    admission.release();
    assertEquals(new QueryAdmission.Status(0, 0, 0, 2, 0, 0), admission.status());
  }

  @Test
  void waitersGetFreedSlotsInArrivalOrder() throws Exception {
    QueryAdmission admission = new QueryAdmission(1, 0, LONG_WAIT);
    admission.acquire(new QueryAdmission.Waiter());
    CompletableFuture<Void> first = acquireAsync(admission, new QueryAdmission.Waiter());
    awaitTrue(() -> admission.status().queued() == 1);
    CompletableFuture<Void> second = acquireAsync(admission, new QueryAdmission.Waiter());
    awaitTrue(() -> admission.status().queued() == 2);

    admission.release();
    first.get(10, TimeUnit.SECONDS);
    assertEquals(new QueryAdmission.Status(1, 1, 1, 2, 0, 0), admission.status());
    assertTrue(!second.isDone(), "the second waiter still waits behind the first");

    admission.release();
    second.get(10, TimeUnit.SECONDS);
    admission.release();
    assertEquals(new QueryAdmission.Status(1, 0, 0, 3, 0, 0), admission.status());
  }

  @Test
  void aFullQueueRejectsAtOnce() throws Exception {
    QueryAdmission admission = new QueryAdmission(1, 1, LONG_WAIT);
    admission.acquire(new QueryAdmission.Waiter());
    CompletableFuture<Void> waiting = acquireAsync(admission, new QueryAdmission.Waiter());
    awaitTrue(() -> admission.status().queued() == 1);
    long start = System.nanoTime();
    QueryExecutionException failure =
        assertThrows(
            QueryExecutionException.class, () -> admission.acquire(new QueryAdmission.Waiter()));
    assertEquals(QueryExecutionException.ADMISSION_REJECTED, failure.diagnosticId());
    assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "rejected without waiting");
    assertEquals(new QueryAdmission.Status(1, 1, 1, 1, 1, 0), admission.status());

    admission.release();
    waiting.get(10, TimeUnit.SECONDS);
    admission.release();
    assertEquals(new QueryAdmission.Status(1, 0, 0, 2, 1, 0), admission.status());
  }

  @Test
  void aWaiterFailsWithTheAdmissionDiagnosticAfterTheWait() {
    QueryAdmission admission = new QueryAdmission(1, 0, Duration.ofMillis(100));
    admission.acquire(new QueryAdmission.Waiter());
    long start = System.nanoTime();
    QueryExecutionException failure =
        assertThrows(
            QueryExecutionException.class, () -> admission.acquire(new QueryAdmission.Waiter()));
    assertEquals(QueryExecutionException.ADMISSION_TIMEOUT, failure.diagnosticId());
    assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(100));
    assertEquals(new QueryAdmission.Status(1, 1, 0, 1, 0, 1), admission.status());
  }

  @Test
  void cancellingAWaiterOrClosingEndsItsWaitWithTheCancellationDiagnostic() throws Exception {
    QueryAdmission admission = new QueryAdmission(1, 0, LONG_WAIT);
    admission.acquire(new QueryAdmission.Waiter());
    QueryAdmission.Waiter cancelled = new QueryAdmission.Waiter();
    CompletableFuture<Void> waiting = acquireAsync(admission, cancelled);
    awaitTrue(() -> admission.status().queued() == 1);
    admission.cancel(cancelled);
    assertCancelled(waiting);

    CompletableFuture<Void> closing = acquireAsync(admission, new QueryAdmission.Waiter());
    awaitTrue(() -> admission.status().queued() == 1);
    admission.close();
    assertCancelled(closing);
    assertEquals(new QueryAdmission.Status(1, 1, 0, 1, 0, 0), admission.status());
    QueryExecutionException afterClose =
        assertThrows(
            QueryExecutionException.class, () -> admission.acquire(new QueryAdmission.Waiter()));
    assertEquals(QueryExecutionException.CANCELLED, afterClose.diagnosticId());
  }

  @Test
  void aParkedStreamKeepsTheOnlySlotUntilItCloses() throws Exception {
    try (Database database =
            Database.open(
                NativeFixtures.bulkDatabase(),
                DatabaseOptions.defaults()
                    .withExecution(new ExecutionOptions(2, Duration.ofMinutes(2), LONG_WAIT))
                    .withMemoryWaitTimeout(Duration.ofMillis(300))
                    .withMaxRunningQueries(1));
        Connection holder = database.connect();
        Connection other = database.connect()) {
      QueryResult parked = holder.query(BULK_QUERY);
      ResultBatch first = parked.next();
      first.close();
      assertEquals(1, database.admissionStatus().running());

      QueryExecutionException timedOut =
          assertThrows(QueryExecutionException.class, () -> other.query(BULK_QUERY).close());
      assertEquals(QueryExecutionException.ADMISSION_TIMEOUT, timedOut.diagnosticId());
      assertEquals(1, database.admissionStatus().timedOut());

      // A waiting execution ends with the cancellation diagnostic when its connection is
      // interrupted.
      CompletableFuture<QueryResult> waiting =
          CompletableFuture.supplyAsync(() -> other.query(BULK_QUERY));
      awaitTrue(() -> database.admissionStatus().queued() == 1);
      other.interrupt();
      ExecutionException interrupted =
          assertThrows(ExecutionException.class, () -> waiting.get(10, TimeUnit.SECONDS));
      assertEquals(
          QueryExecutionException.CANCELLED,
          ((QueryExecutionException) interrupted.getCause()).diagnosticId());

      parked.close();
      awaitTrue(() -> database.admissionStatus().running() == 0);
      try (QueryResult result = other.query(BULK_QUERY)) {
        long rows = 0;
        for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
          rows += batch.rowCount();
          batch.close();
        }
        assertTrue(rows > 0);
      }
      awaitTrue(() -> database.admissionStatus().running() == 0);
      assertEquals(2, database.admissionStatus().admitted());
    }
  }

  private static CompletableFuture<Void> acquireAsync(
      QueryAdmission admission, QueryAdmission.Waiter waiter) {
    return CompletableFuture.runAsync(() -> admission.acquire(waiter));
  }

  private static void assertCancelled(CompletableFuture<Void> waiting) {
    ExecutionException failure =
        assertThrows(ExecutionException.class, () -> waiting.get(10, TimeUnit.SECONDS));
    assertEquals(
        QueryExecutionException.CANCELLED,
        ((QueryExecutionException) failure.getCause()).diagnosticId());
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not reached within 10 s");
      }
      Thread.sleep(5);
    }
  }
}
