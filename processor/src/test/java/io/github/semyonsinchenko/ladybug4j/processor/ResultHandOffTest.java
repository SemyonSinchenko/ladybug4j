package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHandOff;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The bounded hand-off: capacity, FIFO order, first error, discarded batches, bounded waits. */
class ResultHandOffTest {

  private static List<ResultBatch> batches(ResultHolder holder, int count) {
    List<List<Object[]>> values = new ArrayList<>();
    for (int b = 0; b < count; b++) {
      values.add(List.<Object[]>of(new Long[] {(long) b}));
    }
    return ResultBatches.of(List.of("v"), List.of(LogicalTypeId.INT64), values, holder);
  }

  private static long far() {
    return System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
  }

  @Test
  @Timeout(30)
  void exhaustionIsKnownOnceASuccessfulEndIsPublishedAndEveryBatchTaken() {
    ResultHolder holder = ResultBatches.holder(1L << 30);
    ResultHandOff<String> handOff = new ResultHandOff<>(1);
    handOff.workersStarting(1);
    List<ResultBatch> published = batches(holder, 1);
    assertTrue(handOff.offer(published.getFirst()));
    assertTrue(handOff.workerFinished());
    assertTrue(handOff.endProduction(null).isEmpty());
    assertFalse(handOff.exhausted(), "a published batch is left to take");
    handOff.take(far()).unit().close();
    assertTrue(handOff.exhausted(), "the end is published before production is done");
    assertFalse(handOff.productionDone());
    assertFalse(handOff.fail(new IllegalStateException("late")));
    assertTrue(handOff.exhausted(), "a successful end is final");
    handOff.markProductionDone();
    assertTrue(handOff.exhausted());

    ResultHandOff<String> failed = new ResultHandOff<>(1);
    failed.workersStarting(1);
    assertTrue(failed.workerFinished());
    ResultHandOff.closeAll(failed.endProduction(new IllegalStateException("failed")));
    failed.markProductionDone();
    assertFalse(failed.exhausted(), "a failed stream is never exhausted");
    holder.release();
  }

  @Test
  @Timeout(30)
  void timedWaitsSumTheConsumersWaitsIncludingOneInProgress() throws Exception {
    ResultHolder holder = ResultBatches.holder(1L << 30);
    ResultHandOff<String> untimed = new ResultHandOff<>(1);
    untimed.workersStarting(1);
    assertEquals(ResultHandOff.Ready.DEADLINE, untimed.awaitReady(System.nanoTime() + 5_000_000));
    assertEquals(0, untimed.waitedNanos(), "no clock is read without timeWaits");

    ResultHandOff<String> handOff = new ResultHandOff<>(1);
    handOff.timeWaits();
    handOff.workersStarting(1);
    List<ResultBatch> published = batches(holder, 1);
    CompletableFuture<ResultHandOff.Taken<String>> consumer =
        CompletableFuture.supplyAsync(() -> handOff.take(far()));
    long inProgress = 0;
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (inProgress < TimeUnit.MILLISECONDS.toNanos(20) && System.nanoTime() < deadline) {
      Thread.sleep(5);
      inProgress = handOff.waitedNanos();
    }
    assertTrue(
        inProgress >= TimeUnit.MILLISECONDS.toNanos(20),
        "a wait in progress counts: " + inProgress);
    assertTrue(handOff.offer(published.getFirst()));
    ResultHandOff.Taken<String> taken = consumer.get(10, TimeUnit.SECONDS);
    assertSame(published.getFirst(), taken.unit());
    long waited = handOff.waitedNanos();
    assertTrue(waited >= inProgress, "the finished wait " + waited + " covers " + inProgress);
    assertEquals(waited, handOff.waitedNanos(), "no wait runs once the take returned");
    taken.unit().close();
    assertTrue(handOff.workerFinished());
    handOff.productionEnded(null);
    holder.release();
  }

  @Test
  void capacityIsTwicePerWorkerAndAtLeastTwo() {
    assertEquals(2, new ResultHandOff<String>(1).capacity());
    assertEquals(6, new ResultHandOff<String>(3).capacity());
  }

  @Test
  void batchesLeaveInPublicationOrderAndAFullHandOffRefusesMore() {
    ResultHolder holder = ResultBatches.holder(1L << 30);
    ResultHandOff<String> handOff = new ResultHandOff<>(1);
    List<ResultBatch> published = batches(holder, 3);
    assertTrue(handOff.offer(published.get(0)));
    assertTrue(handOff.offer(published.get(1)));
    assertFalse(handOff.offer(published.get(2)), "capacity 2");
    handOff.workersStarting(1);
    assertEquals(ResultHandOff.Park.PARKED, handOff.park("worker"));
    ResultHandOff.Taken<String> first = handOff.take(far());
    assertSame(published.get(0), first.unit());
    assertEquals("worker", first.resume(), "taking a batch resumes a parked worker");
    assertEquals(ResultHandOff.Park.RETRY, handOff.park("worker"), "a slot is free again");
    assertTrue(handOff.offer(published.get(2)));
    assertSame(published.get(1), handOff.take(far()).unit());
    assertSame(published.get(2), handOff.take(far()).unit());
    assertTrue(handOff.workerFinished(), "the last worker ends production");
    handOff.productionEnded(null);
    assertTrue(handOff.take(far()).end());
    for (ResultBatch batch : published) {
      batch.close();
    }
    holder.release();
    assertTrue(holder.isClosed());
  }

  @Test
  void theFirstErrorWinsAndUntakenBatchesAreClosed() {
    ResultHolder holder = ResultBatches.holder(1L << 30);
    ResultHandOff<String> handOff = new ResultHandOff<>(1);
    List<ResultBatch> published = batches(holder, 2);
    handOff.workersStarting(1);
    handOff.offer(published.get(0));
    handOff.offer(published.get(1));
    RuntimeException first = new IllegalStateException("first");
    assertFalse(handOff.fail(first), "a worker still runs");
    assertFalse(handOff.fail(new IllegalStateException("second")));
    assertFalse(handOff.offer(published.get(0)), "a failed hand-off accepts nothing");
    assertEquals(ResultHandOff.Park.STOP, handOff.park("worker"));
    assertTrue(handOff.workerFinished());
    handOff.productionEnded(null);
    assertSame(first, handOff.take(far()).failure(), "the failure before any queued batch");
    assertEquals(0, handOff.queued());
    // Untaken batches are released at once; their bytes return with the region.
    assertEquals(
        0, holder.governor().resultRegion().openMemberBytes(), "untaken batches were released");
    holder.release();
    assertTrue(holder.isClosed());
    assertEquals(0, holder.governor().outstandingBytes(), "the bytes returned with the region");
  }

  @Test
  void aFailureWithNoRunningWorkerEndsProductionOnTheFailingThread() {
    ResultHandOff<String> handOff = new ResultHandOff<>(1);
    handOff.workersStarting(1);
    assertEquals(ResultHandOff.Park.PARKED, parkWhenFull(handOff));
    assertTrue(handOff.fail(new IllegalStateException("cancelled")));
    assertEquals(List.of("worker"), handOff.drainParked());
    handOff.productionEnded(null);
    assertTrue(handOff.productionDone());
    assertFalse(handOff.fail(new IllegalStateException("late")), "production already ended");
  }

  private static ResultHandOff.Park parkWhenFull(ResultHandOff<String> handOff) {
    ResultHolder holder = ResultBatches.holder(1L << 30);
    for (ResultBatch batch : batches(holder, 2)) {
      handOff.offer(batch);
    }
    holder.release();
    return handOff.park("worker");
  }

  @Test
  @Timeout(30)
  void waitsAreBoundedAndWakeOnFailure() throws Exception {
    ResultHandOff<String> handOff = new ResultHandOff<>(1);
    handOff.workersStarting(1);
    long start = System.nanoTime();
    ResultHandOff.Taken<String> empty =
        handOff.take(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100));
    assertNull(empty.unit());
    assertNull(empty.failure());
    assertFalse(empty.end());
    assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(100));

    CompletableFuture<ResultHandOff.Taken<String>> waiting =
        CompletableFuture.supplyAsync(() -> handOff.take(far()));
    Thread.sleep(100);
    RuntimeException cancelled = new IllegalStateException("cancelled");
    long cancelledAt = System.nanoTime();
    handOff.fail(cancelled);
    assertSame(cancelled, waiting.get(5, TimeUnit.SECONDS).failure());
    assertTrue(System.nanoTime() - cancelledAt < TimeUnit.SECONDS.toNanos(1), "woken at once");
  }

  @Test
  void aNextPassReopensTheStreamOnlyWhileItIsHealthy() {
    ResultHandOff<String> handOff = new ResultHandOff<>(2);
    handOff.workersStarting(2);
    assertFalse(handOff.workerFinished());
    assertTrue(handOff.workerFinished(), "the last worker of the pass claims its end");
    assertTrue(handOff.nextPass(1), "a healthy stream opens the next pass");
    assertTrue(handOff.workerFinished(), "the pass's only worker claims its end again");
    assertFalse(handOff.fail(new IllegalStateException("boom")), "the end is already claimed");
    assertFalse(handOff.nextPass(1), "a failed stream ends production instead");

    ResultHandOff<String> closed = new ResultHandOff<>(1);
    closed.workersStarting(1);
    assertTrue(closed.workerFinished());
    closed.closeConsumer();
    assertFalse(closed.nextPass(1), "a closed stream ends production instead");
  }

  @Test
  void aNextPassBeforeThePreviousOneEndedIsRejected() {
    ResultHandOff<String> handOff = new ResultHandOff<>(2);
    handOff.workersStarting(2);
    assertFalse(handOff.workerFinished());
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalStateException.class, () -> handOff.nextPass(1));
  }
}
