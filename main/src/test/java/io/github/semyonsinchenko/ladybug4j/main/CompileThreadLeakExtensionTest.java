package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class CompileThreadLeakExtensionTest {
  @Test
  @Timeout(30)
  void aCompileThreadStartedAfterTheSnapshotThatStaysAliveIsALeak() throws Exception {
    Set<Thread> before = CompileThreadLeakExtension.compileThreads();
    CountDownLatch release = new CountDownLatch(1);
    Thread thread = compileThread(release);
    try {
      List<Thread> leaked = CompileThreadLeakExtension.survivors(before, Duration.ofMillis(50));
      assertEquals(List.of(thread), leaked);
    } finally {
      release.countDown();
      thread.join(10_000);
    }
    assertTrue(CompileThreadLeakExtension.survivors(before, Duration.ofMillis(50)).isEmpty());
  }

  @Test
  @Timeout(30)
  void aCompileThreadThatExitsWithinTheWaitIsNotALeak() throws Exception {
    Set<Thread> before = CompileThreadLeakExtension.compileThreads();
    CountDownLatch release = new CountDownLatch(1);
    Thread thread = compileThread(release);
    Thread releaser =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    Thread.sleep(100);
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                  }
                  release.countDown();
                });
    try {
      assertTrue(CompileThreadLeakExtension.survivors(before, Duration.ofSeconds(10)).isEmpty());
    } finally {
      release.countDown();
      thread.join(10_000);
      releaser.join(10_000);
    }
  }

  @Test
  void aCompileThreadAliveBeforeTheSnapshotIsNotReportedAgain() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    Thread thread = compileThread(release);
    try {
      Set<Thread> before = CompileThreadLeakExtension.compileThreads();
      assertTrue(before.contains(thread));
      assertTrue(CompileThreadLeakExtension.survivors(before, Duration.ofMillis(50)).isEmpty());
    } finally {
      release.countDown();
      thread.join(10_000);
    }
  }

  private static Thread compileThread(CountDownLatch release) {
    return Thread.ofPlatform()
        .name(CompileThreadLeakExtension.THREAD_PREFIX + "leak-test")
        .daemon(true)
        .start(
            () -> {
              try {
                release.await(30, TimeUnit.SECONDS);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
            });
  }
}
