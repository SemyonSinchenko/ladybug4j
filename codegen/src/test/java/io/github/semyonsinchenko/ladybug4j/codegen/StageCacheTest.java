package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The canonical key and the bounded single-flight stage cache (design D8). */
class StageCacheTest {

  private static final Duration WAIT = Duration.ofSeconds(10);

  private static ExpressionStageRegion greaterThan(ExpressionDescription.Function comparison) {
    return region(filter(1, comparison, 0));
  }

  private static ExpressionDescription.Function comparison() {
    return call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 5L));
  }

  private static StageCompiler.Outcome outcome(String detail) {
    return StageCompiler.Outcome.failed(FallbackReason.COMPILE_FAILED, detail, 0, 0, 0);
  }

  @Test
  void aKernelVersionChangeChangesTheKey() {
    ExpressionDescription.Function current = comparison();
    KernelDescriptor kernel = current.kernel();
    KernelDescriptor next =
        new KernelDescriptor(
            kernel.implementation(),
            kernel.inputTypes(),
            kernel.outputType(),
            kernel.nullRule(),
            kernel.errorBehavior(),
            kernel.sideEffect(),
            kernel.capability(),
            kernel.costPerRow(),
            kernel.kernelVersion() + 1,
            kernel.templateAbiVersion(),
            kernel.nativeSource());
    ExpressionDescription.Function changed =
        new ExpressionDescription.Function(
            current.overload(), next, current.children(), current.type(), current.source());
    CodegenOptions options = CodegenOptions.defaults();
    SpeciesPolicy policy = SpeciesPolicy.of(256);
    StageCacheKey before =
        StageCacheKey.of(StageIRBuilder.build(greaterThan(current)), policy, options);
    StageCacheKey after =
        StageCacheKey.of(StageIRBuilder.build(greaterThan(changed)), policy, options);
    assertNotEquals(before, after);
    assertNotEquals(before.className(), after.className());
    assertNotEquals(
        before,
        StageCacheKey.of(
            StageIRBuilder.build(greaterThan(current)), SpeciesPolicy.of(128), options));
    assertNotEquals(
        before,
        StageCacheKey.of(
            StageIRBuilder.build(greaterThan(current)), policy, options.withVerify(true)));
    StageCache cache = new StageCache(8);
    AtomicInteger compiles = new AtomicInteger();
    cache.getOrCompile(before, () -> outcome("v1-" + compiles.incrementAndGet()), WAIT);
    StageCache.Lookup lookup =
        cache.getOrCompile(after, () -> outcome("v2-" + compiles.incrementAndGet()), WAIT);
    assertEquals(StageCache.Status.MISS, lookup.status());
    assertEquals(2, compiles.get());
  }

  @Test
  void keysSharingAHashReturnOnlyTheirOwnStage() {
    StageCache cache = new StageCache(8);
    StageCacheKey left = new StageCacheKey("left", 7);
    StageCacheKey right = new StageCacheKey("right", 7);
    StageCompiler.Outcome leftOutcome = outcome("left");
    StageCompiler.Outcome rightOutcome = outcome("right");
    cache.getOrCompile(left, () -> leftOutcome, WAIT);
    cache.getOrCompile(right, () -> rightOutcome, WAIT);
    assertSame(leftOutcome, cache.getOrCompile(left, () -> outcome("x"), WAIT).outcome());
    assertSame(rightOutcome, cache.getOrCompile(right, () -> outcome("x"), WAIT).outcome());
    assertEquals(
        StageCache.Status.HIT, cache.getOrCompile(left, () -> outcome("x"), WAIT).status());
  }

  @Test
  void theCacheStaysAtItsCapacity() {
    StageCache cache = new StageCache(4);
    for (int i = 0; i < 20; i++) {
      String text = "key" + i;
      cache.getOrCompile(new StageCacheKey(text, text.hashCode()), () -> outcome(text), WAIT);
      assertTrue(cache.size() <= 4);
    }
    assertEquals(4, cache.size());
    assertTrue(cache.contains(new StageCacheKey("key19", "key19".hashCode())));
    assertTrue(!cache.contains(new StageCacheKey("key0", "key0".hashCode())));
  }

  @Test
  @Timeout(60)
  void concurrentMissesCompileOnceAndALongWaitFallsBack() throws Exception {
    StageCache cache = new StageCache(8);
    StageCacheKey key = new StageCacheKey("shared", 1);
    AtomicInteger compiles = new AtomicInteger();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    StageCompiler.Outcome compiled = outcome("compiled");
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      Future<StageCache.Lookup> owner =
          pool.submit(
              () ->
                  cache.getOrCompile(
                      key,
                      () -> {
                        compiles.incrementAndGet();
                        started.countDown();
                        try {
                          release.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                        return compiled;
                      },
                      WAIT));
      assertTrue(started.await(10, TimeUnit.SECONDS));
      StageCache.Lookup timedOut =
          cache.getOrCompile(key, () -> outcome("second"), Duration.ofMillis(50));
      assertEquals(StageCache.Status.TIMEOUT, timedOut.status());
      assertNull(timedOut.outcome());
      List<Future<StageCache.Lookup>> waiters = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        waiters.add(pool.submit(() -> cache.getOrCompile(key, () -> outcome("dup"), WAIT)));
      }
      release.countDown();
      assertEquals(StageCache.Status.MISS, owner.get(10, TimeUnit.SECONDS).status());
      for (Future<StageCache.Lookup> waiter : waiters) {
        StageCache.Lookup lookup = waiter.get(10, TimeUnit.SECONDS);
        assertEquals(StageCache.Status.HIT, lookup.status());
        assertSame(compiled, lookup.outcome());
      }
      assertEquals(1, compiles.get());
    } finally {
      pool.shutdownNow();
      assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  void aThrowingCompilationIsACachedFailureNotAnException() {
    StageCache cache = new StageCache(8);
    StageCacheKey key = new StageCacheKey("throws", 1);
    StageCache.Lookup lookup =
        cache.getOrCompile(
            key,
            () -> {
              throw new IllegalStateException("renderer bug");
            },
            WAIT);
    assertEquals(StageCache.Status.MISS, lookup.status());
    assertEquals(FallbackReason.COMPILE_FAILED, lookup.outcome().failure());
    assertTrue(lookup.outcome().detail().contains("renderer bug"));
    StageCache.Lookup again = cache.getOrCompile(key, () -> outcome("x"), WAIT);
    assertEquals(StageCache.Status.HIT, again.status());
    assertSame(lookup.outcome(), again.outcome());
  }

  @Test
  @Timeout(60)
  void aWaiterOnACompilationEndingInAnErrorGetsAFailedOutcome() throws Exception {
    StageCache cache = new StageCache(8);
    StageCacheKey key = new StageCacheKey("error", 1);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<StageCache.Lookup> owner =
          pool.submit(
              () ->
                  cache.getOrCompile(
                      key,
                      () -> {
                        started.countDown();
                        try {
                          release.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                        throw new StackOverflowError("deep template");
                      },
                      WAIT));
      assertTrue(started.await(10, TimeUnit.SECONDS));
      java.util.concurrent.atomic.AtomicReference<Thread> waiting =
          new java.util.concurrent.atomic.AtomicReference<>();
      Future<StageCache.Lookup> waiter =
          pool.submit(
              () -> {
                waiting.set(Thread.currentThread());
                return cache.getOrCompile(key, () -> outcome("dup"), WAIT);
              });
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (waiting.get() == null || waiting.get().getState() != Thread.State.TIMED_WAITING) {
        assertTrue(System.nanoTime() < deadline, "the waiter never parked on the entry");
        Thread.onSpinWait();
      }
      release.countDown();
      java.util.concurrent.ExecutionException ownerFailure =
          org.junit.jupiter.api.Assertions.assertThrows(
              java.util.concurrent.ExecutionException.class, () -> owner.get(10, TimeUnit.SECONDS));
      assertTrue(ownerFailure.getCause() instanceof StackOverflowError);
      StageCache.Lookup lookup = waiter.get(10, TimeUnit.SECONDS);
      assertEquals(FallbackReason.COMPILE_FAILED, lookup.outcome().failure());
      assertTrue(lookup.outcome().detail().contains("deep template"), lookup.outcome().detail());
    } finally {
      release.countDown();
      pool.shutdownNow();
      assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  @Timeout(60)
  void aRegionWaitingTooLongForACompilationFallsBackWithCompileTimeout() throws Exception {
    ExpressionStageRegion region = greaterThan(comparison());
    SpeciesPolicy policy = SpeciesPolicy.of(256);
    CodegenOptions options =
        new CodegenOptions(
            CodegenOptions.Mode.EAGER,
            2,
            8,
            200_000,
            Duration.ofMillis(50),
            0.25,
            false,
            CodegenOptions.Fault.NONE);
    StageCache cache = new StageCache(8);
    StageCacheKey key = StageCacheKey.of(StageIRBuilder.build(region), policy, options);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread owner =
        new Thread(
            () ->
                cache.getOrCompile(
                    key,
                    () -> {
                      started.countDown();
                      try {
                        release.await(30, TimeUnit.SECONDS);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      return outcome("late");
                    },
                    WAIT));
    owner.start();
    try {
      assertTrue(started.await(10, TimeUnit.SECONDS));
      RegionCompilation compilation = RegionCompilation.analyze(null, region, policy);
      compilation.compile(
          cache,
          options,
          policy,
          new StringKernelPolicy(),
          StringKernelPolicy.currentMachineFacts());
      assertEquals(FallbackReason.COMPILE_TIMEOUT, compilation.fallback());
      assertTrue(!compilation.generated());
    } finally {
      release.countDown();
      owner.join(10_000);
    }
  }

  @Test
  @Timeout(60)
  void anEvictedUnusedStageLoaderIsReclaimed() throws Exception {
    StageCache cache = new StageCache(2);
    WeakReference<ClassLoader> loader = compileAndEvict(cache);
    for (int i = 0; i < 50 && loader.get() != null; i++) {
      System.gc();
      Thread.sleep(50);
    }
    assertNull(loader.get(), "the evicted stage's class loader is collectable");
  }

  private static WeakReference<ClassLoader> compileAndEvict(StageCache cache) {
    ExpressionStageRegion region = greaterThan(comparison());
    SpeciesPolicy policy = SpeciesPolicy.of(256);
    CodegenOptions options = CodegenOptions.defaults();
    RegionCompilation compilation = RegionCompilation.analyze(null, region, policy);
    compilation.compile(
        cache, options, policy, new StringKernelPolicy(), StringKernelPolicy.currentMachineFacts());
    assertTrue(compilation.generated());
    WeakReference<ClassLoader> loader =
        new WeakReference<>(compilation.factory.type().getClassLoader());
    for (int i = 0; i < 4; i++) {
      String text = "filler" + i;
      cache.getOrCompile(new StageCacheKey(text, i), () -> outcome(text), WAIT);
    }
    assertTrue(!cache.contains(compilation.key));
    return loader;
  }
}
