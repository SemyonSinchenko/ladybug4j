package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** WAL inspection reads through a descriptor that thread interrupts do not close. */
class WalInterruptTest {

  private static final Path WAL = WalFixtures.path("enabled/update-sequence-named.wal");

  @Test
  void pendingInterruptLeavesTheReportAndTheFlagIntact() throws Exception {
    WalInspector.Report expected = WalInspector.inspect(WAL);
    assertFalse(expected.records().isEmpty());
    AtomicReference<Object> outcome = new AtomicReference<>();
    Thread inspector =
        new Thread(
            () -> {
              Thread.currentThread().interrupt();
              try {
                WalInspector.Report report = WalInspector.inspect(WAL);
                outcome.set(
                    report.equals(expected) && Thread.currentThread().isInterrupted()
                        ? Boolean.TRUE
                        : report);
              } catch (Throwable t) {
                outcome.set(t);
              }
            });
    inspector.start();
    inspector.join(10_000);
    assertEquals(Boolean.TRUE, outcome.get());
    assertEquals(expected, WalInspector.inspect(WAL));
  }

  @Test
  void interruptsDuringRecordReadsLeaveTheReportAndTheFlagIntact() throws Exception {
    WalInspector.Report expected = WalInspector.inspect(WAL);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean allEqual = new AtomicBoolean(true);
    AtomicBoolean flagSeen = new AtomicBoolean();
    CountDownLatch started = new CountDownLatch(1);
    Thread inspector =
        new Thread(
            () -> {
              started.countDown();
              try {
                for (int round = 0; round < 200; round++) {
                  if (!WalInspector.inspect(WAL).equals(expected)) {
                    allEqual.set(false);
                  }
                }
                flagSeen.set(Thread.currentThread().isInterrupted());
              } catch (Throwable t) {
                failure.set(t);
              }
            });
    inspector.start();
    started.await();
    while (inspector.isAlive()) {
      inspector.interrupt();
      Thread.onSpinWait();
    }
    inspector.join(30_000);
    assertNull(failure.get());
    assertTrue(allEqual.get(), "an interrupted inspection produced a different report");
    assertTrue(flagSeen.get(), "the inspection cleared the interrupt status");
    assertEquals(expected, WalInspector.inspect(WAL));
  }
}
