package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The scheduler's guarantees that change 124.14 checked for both implementations it measured, kept
 * for the executor: a fixed number of named daemon worker threads that never grows while every
 * thread is blocked, queued jobs in submission order, queued jobs cancelled on the closing thread,
 * and jobs rejected once closed.
 */
@Timeout(60)
class TaskSchedulerGuaranteesTest {

  @Test
  void theThreadCountStaysFixedWhenEveryThreadBlocks() throws Exception {
    try (TaskScheduler scheduler = TaskScheduler.create(3)) {
      Set<Thread> ran = ConcurrentHashMap.newKeySet();
      CountDownLatch release = new CountDownLatch(1);
      List<Future<Object>> jobs = new ArrayList<>();
      for (int i = 0; i < 12; i++) {
        jobs.add(
            scheduler.submit(
                () -> {
                  ran.add(Thread.currentThread());
                  // A blocking wait that is not a managed block: no compensation thread.
                  release.await(20, TimeUnit.SECONDS);
                  return null;
                }));
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (ran.size() < 3 && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      Thread.sleep(100);
      assertEquals(3, ran.size(), "every thread runs one blocked job, and no more threads start");
      assertEquals(9, scheduler.queuedJobs());
      release.countDown();
      for (Future<Object> job : jobs) {
        job.get(20, TimeUnit.SECONDS);
      }
      assertTrue(scheduler.workerThreads().size() <= 3, scheduler.workerThreads().toString());
      for (Thread thread : ran) {
        assertTrue(thread.getName().startsWith("ladybug4j-worker-"), thread.getName());
        assertTrue(thread.isDaemon());
        assertTrue(scheduler.isWorkerThread(thread));
      }
      assertFalse(scheduler.isWorkerThread(Thread.currentThread()));
    }
  }

  @Test
  void queuedJobsRunInSubmissionOrder() throws Exception {
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      List<Integer> order = java.util.Collections.synchronizedList(new ArrayList<>());
      CountDownLatch started = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      Future<Object> first =
          scheduler.submit(
              () -> {
                started.countDown();
                release.await(20, TimeUnit.SECONDS);
                return null;
              });
      assertTrue(started.await(10, TimeUnit.SECONDS));
      List<Future<Object>> rest = new ArrayList<>();
      for (int i = 0; i < 20; i++) {
        int index = i;
        rest.add(
            scheduler.submit(
                () -> {
                  order.add(index);
                  return null;
                }));
      }
      release.countDown();
      first.get(20, TimeUnit.SECONDS);
      for (Future<Object> job : rest) {
        job.get(20, TimeUnit.SECONDS);
      }
      List<Integer> expected = new ArrayList<>();
      for (int i = 0; i < 20; i++) {
        expected.add(i);
      }
      assertEquals(expected, order);
    }
  }

  @Test
  void closingCancelsQueuedJobsOnTheClosingThreadAndRejectsNewOnes() throws Exception {
    TaskScheduler scheduler = TaskScheduler.create(1);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Future<Object> running =
        scheduler.submit(
            () -> {
              started.countDown();
              release.await(20, TimeUnit.SECONDS);
              return null;
            });
    assertTrue(started.await(10, TimeUnit.SECONDS));
    Set<Thread> cancelledOn = ConcurrentHashMap.newKeySet();
    java.util.concurrent.FutureTask<Void> queued =
        new java.util.concurrent.FutureTask<>(() -> null) {
          @Override
          protected void done() {
            if (isCancelled()) {
              cancelledOn.add(Thread.currentThread());
            }
          }
        };
    scheduler.execute(queued);
    assertEquals(1, scheduler.queuedJobs());
    // The running job holds the only thread until the queued one was cancelled by the close.
    Thread closer = new Thread(() -> scheduler.close(Duration.ofSeconds(20)));
    closer.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!queued.isCancelled() && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    assertTrue(
        queued.isCancelled(),
        "queued job: done "
            + queued.isDone()
            + ", still queued "
            + scheduler.queuedJobs()
            + ", closer alive "
            + closer.isAlive()
            + ", workers "
            + scheduler.workerThreads());
    release.countDown();
    closer.join(30_000);
    assertEquals(Set.of(closer), cancelledOn, "cancelled on the closing thread");
    running.get(1, TimeUnit.SECONDS);
    assertThrows(CancellationException.class, queued::get);
    assertThrows(RejectedExecutionException.class, () -> scheduler.submit(() -> null));
    for (Thread worker : scheduler.workerThreads()) {
      worker.join(10_000);
      assertFalse(worker.isAlive(), "the worker threads ended");
    }
  }
}
