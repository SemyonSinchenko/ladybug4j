package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The adaptive background compile service. */
class CompileServiceTest {

  private static final Duration JOIN = Duration.ofSeconds(10);

  private static CodegenOptions options(int threads, int queue, Duration timeout) {
    return new CodegenOptions(
        CodegenOptions.Mode.ADAPTIVE,
        2,
        16,
        CodegenOptions.HUGE_METHOD_LIMIT,
        timeout,
        false,
        CodegenOptions.Fault.NONE,
        java.time.Duration.ZERO,
        threads,
        queue,
        CodegenOptions.WarmUp.RUNS,
        false);
  }

  /** An adaptive region with an explicit cache key, so tests control deduplication. */
  private static AdaptiveRegion adaptiveRegion(String key, CodegenOptions options) {
    ExpressionStageRegion region =
        region(
            filter(
                1,
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    literal(LogicalTypeId.INT64, 5L)),
                0));
    RegionCompilation compilation = RegionCompilation.analyze(null, region);
    compilation.key = new StageCacheKey(key, key.hashCode());
    return new AdaptiveRegion(compilation, options);
  }

  private static void await(String what, BooleanSupplier condition) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timeout waiting for " + what);
      }
      try {
        Thread.sleep(5);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted waiting for " + what, interrupted);
      }
    }
  }

  @Test
  @Timeout(60)
  void twoRegionsWithOneKeyShareOneCompilation() {
    CodegenOptions options = options(2, 4, JOIN);
    StageCache cache = new StageCache(16);
    CompileService service = new CompileService(cache, options);
    CountDownLatch gate = new CountDownLatch(1);
    service.testGate(gate);
    try {
      AdaptiveRegion first = adaptiveRegion("shared", options);
      AdaptiveRegion second = adaptiveRegion("shared", options);
      first.request(service, 1);
      second.request(service, 2);
      await("both requests to queue", () -> service.queuedRequests() == 1);
      gate.countDown();
      await("the first region", () -> first.state() == AdaptiveRegion.State.GENERATED);
      await("the second region", () -> second.state() == AdaptiveRegion.State.GENERATED);
      assertSame(
          first.compilation.factory,
          second.compilation.factory,
          "one compile produced the factories both regions bind");
    } finally {
      gate.countDown();
      assertTrue(service.close(JOIN));
    }
  }

  @Test
  @Timeout(60)
  void aCompileLongerThanTheTimeoutFallsBackWithCompileTimeout() throws Exception {
    CodegenOptions options = options(1, 4, Duration.ofMillis(100));
    StageCache cache = new StageCache(16);
    CompileService service = new CompileService(cache, options);
    CountDownLatch gate = new CountDownLatch(1);
    service.testGate(gate);
    try {
      AdaptiveRegion region = adaptiveRegion("timeout", options);
      region.request(service, 1);
      await("the timeout", () -> region.state() == AdaptiveRegion.State.FAILED);
      assertEquals("COMPILE_TIMEOUT", region.status());
      gate.countDown();
      Thread.sleep(200);
      assertEquals("COMPILE_TIMEOUT", region.status(), "the late result is discarded");
    } finally {
      gate.countDown();
      assertTrue(service.close(JOIN));
    }
  }

  @Test
  @Timeout(60)
  void aFullQueueRejectsTheRequestAndResetsTheCount() {
    CodegenOptions options = options(1, 1, JOIN);
    StageCache cache = new StageCache(16);
    CompileService service = new CompileService(cache, options);
    CountDownLatch gate = new CountDownLatch(1);
    service.testGate(gate);
    try {
      AdaptiveRegion running = adaptiveRegion("running", options);
      AdaptiveRegion queued = adaptiveRegion("queued", options);
      AdaptiveRegion rejected = adaptiveRegion("rejected", options);
      rejected.addBatches(5);
      running.request(service, 1);
      queued.request(service, 2);
      rejected.request(service, 3);
      assertEquals(AdaptiveRegion.State.QUEUE_FULL, rejected.state());
      assertEquals(0, rejected.batches(), "a rejected request resets the batch count");
      gate.countDown();
      await("the running compile", () -> running.state() == AdaptiveRegion.State.GENERATED);
    } finally {
      gate.countDown();
      assertTrue(service.close(JOIN));
    }
  }

  @Test
  @Timeout(60)
  void cancellingTheOnlyWaiterDropsAQueuedCompile() throws Exception {
    CodegenOptions options = options(1, 4, JOIN);
    StageCache cache = new StageCache(16);
    CompileService service = new CompileService(cache, options);
    CountDownLatch gate = new CountDownLatch(1);
    service.testGate(gate);
    try {
      AdaptiveRegion running = adaptiveRegion("running", options);
      AdaptiveRegion queued = adaptiveRegion("queued", options);
      running.request(service, 1);
      queued.request(service, 2);
      await("both requests", () -> service.queuedRequests() == 2);
      service.executionCancelled(2);
      assertEquals(AdaptiveRegion.State.IDLE, queued.state());
      assertFalse(cache.contains(queued.key()), "the cancelled entry left the cache");
      gate.countDown();
      await("the running compile", () -> running.state() == AdaptiveRegion.State.GENERATED);
      Thread.sleep(100);
      assertEquals(AdaptiveRegion.State.IDLE, queued.state(), "the queued compile never ran");
    } finally {
      gate.countDown();
      assertTrue(service.close(JOIN));
    }
  }

  @Test
  @Timeout(60)
  void closeStopsEveryCompileThread() throws Exception {
    CodegenOptions options = options(2, 4, JOIN);
    StageCache cache = new StageCache(16);
    CompileService service = new CompileService(cache, options);
    CountDownLatch gate = new CountDownLatch(1);
    service.testGate(gate);
    AdaptiveRegion region = adaptiveRegion("closing", options);
    region.request(service, 1);
    await("the compile to start", () -> region.state() == AdaptiveRegion.State.COMPILING);
    // Close is cooperative: it drains the queue and waits for a running compile, never interrupts.
    gate.countDown();
    assertTrue(service.close(JOIN));
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (compileThreadAlive()) {
      assertTrue(System.nanoTime() < deadline, "a compile thread is still alive");
      Thread.sleep(10);
    }
  }

  private static boolean compileThreadAlive() {
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.isAlive() && thread.getName().startsWith("ladybug4j-compile-")) {
        return true;
      }
    }
    return false;
  }
}
