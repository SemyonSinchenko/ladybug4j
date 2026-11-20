package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.SideEffect;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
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
            kernel.definition(),
            kernel.inputTypes(),
            kernel.outputType(),
            kernel.nullRule(),
            kernel.errorBehavior(),
            kernel.sideEffect(),
            kernel.capability(),
            kernel.costPerRow(),
            kernel.kernelVersion() + 1,
            kernel.kernelAbiVersion(),
            kernel.unfusableReason(),
            kernel.nativeSource(),
            List.of());
    ExpressionDescription.Function changed =
        new ExpressionDescription.Function(
            current.overload(), next, current.children(), current.type(), current.source());
    CodegenOptions options = CodegenOptions.defaults();
    StageCacheKey before = StageCacheKey.of(StageIRBuilder.build(greaterThan(current)), options);
    StageCacheKey after = StageCacheKey.of(StageIRBuilder.build(greaterThan(changed)), options);
    assertNotEquals(before, after);
    assertNotEquals(before.className(), after.className());
    assertNotEquals(
        before,
        StageCacheKey.of(StageIRBuilder.build(greaterThan(current)), options.withVerify(true)));
    StageIR ir = StageIRBuilder.build(greaterThan(current));
    assertNotEquals(
        StageCacheKey.of(ir, options, 1, "fingerprint-a"),
        StageCacheKey.of(ir, options, 1, "fingerprint-b"),
        "the body fingerprint is part of the key");
    assertNotEquals(
        StageCacheKey.of(ir, options, 1, "fingerprint-a"),
        StageCacheKey.of(ir, options, 2, "fingerprint-a"),
        "the emitter version is part of the key");
    StageCache cache = new StageCache(8);
    AtomicInteger compiles = new AtomicInteger();
    cache.getOrCompile(before, () -> outcome("v1-" + compiles.incrementAndGet()), WAIT);
    StageCache.Lookup lookup =
        cache.getOrCompile(after, () -> outcome("v2-" + compiles.incrementAndGet()), WAIT);
    assertEquals(StageCache.Status.MISS, lookup.status());
    assertEquals(2, compiles.get());
  }

  /** {@code c0 > c0} over one plain column of {@code type} with the given nullability. */
  private static StageIR selfComparison(PhysicalTypeId type, boolean nullable) {
    KernelDescriptor kernel =
        KernelDescriptors.lookup(ScalarImplementation.GREATER_THAN, List.of(type, type))
            .orElseThrow();
    LogicalType any = LogicalType.of(LogicalTypeId.ANY);
    StageIR.Column column =
        new StageIR.Column(new DataPos(0, 0), any, type, nullable, StageIR.Encoding.PLAIN, 0);
    StageIR.Node read =
        new StageIR.Node(
            0,
            StageIR.Op.COLUMN,
            List.of(),
            null,
            -1,
            0,
            any,
            type,
            nullable,
            StageIR.Encoding.PLAIN,
            0,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            TestRegions.source("c0"),
            0,
            -1);
    StageIR.Node compare =
        new StageIR.Node(
            1,
            StageIR.Op.CALL,
            List.of(0, 0),
            kernel,
            -1,
            -1,
            LogicalType.of(LogicalTypeId.BOOL),
            PhysicalTypeId.BOOL,
            nullable,
            StageIR.Encoding.PLAIN,
            0,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            TestRegions.source("gt"),
            0,
            -1);
    return new StageIR(
        new ExpressionStageRegion(List.of(), List.of(), List.of(), List.of(), Set.of()),
        List.of(column),
        List.of(read, compare),
        List.of(),
        List.of(),
        List.of());
  }

  @Test
  void inputNullabilityAndPhysicalTypeArePartOfTheKey() {
    CodegenOptions options = CodegenOptions.defaults();
    StageCacheKey nullable = StageCacheKey.of(selfComparison(PhysicalTypeId.INT64, true), options);
    assertEquals(
        nullable,
        StageCacheKey.of(selfComparison(PhysicalTypeId.INT64, true), options),
        "the key is canonical");
    assertNotEquals(
        nullable,
        StageCacheKey.of(selfComparison(PhysicalTypeId.INT64, false), options),
        "input nullability is part of the key");
    assertNotEquals(
        nullable,
        StageCacheKey.of(selfComparison(PhysicalTypeId.INT32, true), options),
        "the input physical type is part of the key");
  }

  @Test
  void verificationAndFaultModesArePartOfTheKeyAndCompileTimingSettingsAreNot() {
    StageIR ir = StageIRBuilder.build(greaterThan(comparison()));
    CodegenOptions options = CodegenOptions.defaults();
    StageCacheKey base = StageCacheKey.of(ir, options);
    assertNotEquals(base, StageCacheKey.of(ir, options.withVerify(true)), "verification mode");
    for (CodegenOptions.Fault fault : CodegenOptions.Fault.values()) {
      if (fault != options.fault()) {
        assertNotEquals(base, StageCacheKey.of(ir, options.withFault(fault)), "fault " + fault);
      }
    }
    // Settings that only decide when or whether to compile leave the key alone.
    assertEquals(base, StageCacheKey.of(ir, options.withMode(CodegenOptions.Mode.EAGER)));
    assertEquals(base, StageCacheKey.of(ir, options.withAdaptiveBatchThreshold(1)));
  }

  @Test
  void stagesDifferingOnlyInALiteralShareOneKey() {
    CodegenOptions options = CodegenOptions.defaults();
    ExpressionDescription.Function seven =
        call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 7L));
    assertEquals(
        StageCacheKey.of(StageIRBuilder.build(greaterThan(comparison())), options),
        StageCacheKey.of(StageIRBuilder.build(greaterThan(seven)), options));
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
  void aPeekMissNeitherCompilesNorInserts() {
    StageCache cache = new StageCache(4);
    StageCacheKey key = new StageCacheKey("cold", 1);
    assertNull(cache.peek(key));
    assertEquals(0, cache.size(), "a cold peek leaves the cache untouched");
    assertTrue(!cache.contains(key));
  }

  @Test
  void aPeekHitReturnsTheCachedStage() {
    StageCache cache = new StageCache(4);
    StageCacheKey key = new StageCacheKey("warm", 1);
    StageCompiler.Outcome outcome = compiled();
    cache.getOrCompile(key, () -> outcome, WAIT);
    assertSame(outcome, cache.peek(key));
    assertEquals(1, cache.size());
  }

  private static StageCompiler.Outcome compiled() {
    RegionCompilation compilation = TestStages.compile(greaterThan(comparison()));
    return new StageCompiler.Outcome(compilation.factory, null, null, 0, 0, 0);
  }

  @Test
  void aPeekOfACompilationInFlightReturnsNothing() {
    StageCache cache = new StageCache(4);
    StageCacheKey key = new StageCacheKey("flying", 1);
    java.util.concurrent.CompletableFuture<StageCompiler.Outcome> entry = cache.insert(key);
    assertNotNull(entry);
    assertNull(cache.peek(key));
    entry.complete(compiled());
    assertNotNull(cache.peek(key));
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
    CodegenOptions options =
        new CodegenOptions(
            CodegenOptions.Mode.EAGER,
            2,
            8,
            200_000,
            Duration.ofMillis(50),
            false,
            CodegenOptions.Fault.NONE,
            10_000,
            1,
            16);
    StageCache cache = new StageCache(8);
    StageCacheKey key = StageCacheKey.of(StageIRBuilder.build(region), options);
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
      RegionCompilation compilation = RegionCompilation.analyze(null, region);
      compilation.compile(cache, options);
      assertEquals(FallbackReason.COMPILE_TIMEOUT, compilation.fallback());
      assertTrue(!compilation.generated());
    } finally {
      release.countDown();
      owner.join(10_000);
    }
  }

  @Test
  void theCacheHoldsNoStrongReferenceToAnEvictedHiddenStage() {
    StageCache cache = new StageCache(2);
    CodegenOptions options = CodegenOptions.defaults();
    RegionCompilation compilation = RegionCompilation.analyze(null, greaterThan(comparison()));
    compilation.compile(cache, options);
    assertTrue(compilation.generated());
    CompiledStageFactory factory = compilation.factory;
    assertEquals(CompiledStageFactory.Form.HIDDEN, factory.form());
    assertTrue(reaches(cache, factory), "the walk finds a cached stage");
    evictAll(cache);
    assertFalse(cache.contains(compilation.key));
    assertFalse(reaches(cache, factory), "the cache still references the evicted stage");
  }

  @Test
  void theCacheHoldsNoStrongReferenceToAnEvictedLoaderFormStage() {
    StageCache cache = new StageCache(2);
    StageCompiler.Outcome outcome = compileLoaderForm();
    StageCacheKey key = new StageCacheKey("loader-form", 1);
    cache.getOrCompile(key, () -> outcome, WAIT);
    assertTrue(reaches(cache, outcome.factory()), "the walk finds a cached stage");
    evictAll(cache);
    assertFalse(cache.contains(key));
    assertFalse(reaches(cache, outcome.factory()), "the cache still references the evicted stage");
  }

  private static void evictAll(StageCache cache) {
    for (int i = 0; i < 4; i++) {
      String text = "filler" + i;
      cache.getOrCompile(new StageCacheKey(text, i), () -> outcome(text), WAIT);
    }
  }

  /**
   * Whether the object graph reachable from {@code cache} holds {@code factory}, its class, its
   * constructor, or its class's loader. Project objects are walked field by field, JDK containers
   * through their public API; any other JDK type fails the walk, so the check cannot silently miss
   * a new kind of field.
   */
  private static boolean reaches(StageCache cache, CompiledStageFactory factory) {
    Class<?> type = factory.type();
    // A hidden stage shares the application loader; only a loader-form stage owns its loader.
    ClassLoader loader =
        type.getClassLoader() == StageCacheTest.class.getClassLoader()
            ? null
            : type.getClassLoader();
    Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    ArrayDeque<Object> pending = new ArrayDeque<>();
    pending.add(cache);
    while (!pending.isEmpty()) {
      Object current = pending.poll();
      if (!seen.add(current)) {
        continue;
      }
      if (current == factory || current == type || current == loader) {
        return true;
      }
      switch (current) {
        case Class<?> other -> {
          if (loader != null && other.getClassLoader() == loader) {
            return true;
          }
        }
        case Constructor<?> constructor -> pending.add(constructor.getDeclaringClass());
        case String ignored -> {}
        case Number ignored -> {}
        case Boolean ignored -> {}
        case Character ignored -> {}
        case Enum<?> ignored -> {}
        case java.time.Duration ignored -> {}
        case Map<?, ?> map -> {
          for (Map.Entry<?, ?> entry : map.entrySet()) {
            addIfPresent(pending, entry.getKey());
            addIfPresent(pending, entry.getValue());
          }
        }
        case Collection<?> collection -> collection.forEach(item -> addIfPresent(pending, item));
        case CompletableFuture<?> future -> {
          if (future.isDone() && !future.isCompletedExceptionally()) {
            addIfPresent(pending, future.getNow(null));
          }
        }
        default -> {
          if (current.getClass().isArray()) {
            if (!current.getClass().getComponentType().isPrimitive()) {
              for (int i = 0; i < Array.getLength(current); i++) {
                addIfPresent(pending, Array.get(current, i));
              }
            }
          } else {
            addFields(pending, current);
          }
        }
      }
    }
    return false;
  }

  private static void addFields(ArrayDeque<Object> pending, Object current) {
    String name = current.getClass().getName();
    assertTrue(
        name.startsWith("io.github.semyonsinchenko.ladybug4j."),
        "the reference walk cannot inspect " + name);
    for (Class<?> c = current.getClass(); c != Object.class; c = c.getSuperclass()) {
      for (Field field : c.getDeclaredFields()) {
        if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
          continue;
        }
        field.setAccessible(true);
        try {
          addIfPresent(pending, field.get(current));
        } catch (IllegalAccessException e) {
          throw new AssertionError("cannot read " + c.getName() + "." + field.getName(), e);
        }
      }
    }
  }

  private static void addIfPresent(ArrayDeque<Object> pending, Object value) {
    if (value != null) {
      pending.add(value);
    }
  }

  @Test
  @Tag("gc")
  @Timeout(60)
  void anEvictedUnusedHiddenStageClassIsReclaimed() throws Exception {
    StageCache cache = new StageCache(2);
    WeakReference<Class<?>> type = compileAndEvict(cache);
    awaitCleared(type);
  }

  @Test
  @Tag("gc")
  @Timeout(60)
  void anEvictedUnusedLoaderFormStageClassIsReclaimed() throws Exception {
    StageCache cache = new StageCache(2);
    WeakReference<ClassLoader> loader = compileAndEvictLoader(cache);
    awaitCleared(loader);
  }

  private static void awaitCleared(WeakReference<?> reference) throws InterruptedException {
    for (int i = 0; i < 50 && reference.get() != null; i++) {
      System.gc();
      Thread.sleep(50);
    }
    assertNull(reference.get(), "the evicted stage is collectable");
  }

  private static WeakReference<Class<?>> compileAndEvict(StageCache cache) {
    ExpressionStageRegion region = greaterThan(comparison());
    RegionCompilation compilation = compileAndEvict(cache, region);
    return new WeakReference<>(compilation.factory.type());
  }

  private static StageCompiler.Outcome compileLoaderForm() {
    ExpressionStageRegion region = greaterThan(comparison());
    StageIR ir = StageIRBuilder.build(region);
    Partition partition =
        Partition.of(ir, Capabilities.classify(ir), CodegenOptions.MAX_NODES_PER_RUN);
    String className = "Stage_loaderform";
    String source = StageEmitter.render(ir, partition, className);
    StageCompiler.Outcome outcome = StageCompiler.compile(source, className, 1_000_000, 0, false);
    assertNotNull(outcome.factory(), outcome.detail());
    assertEquals(CompiledStageFactory.Form.LOADER, outcome.factory().form());
    return outcome;
  }

  private static WeakReference<ClassLoader> compileAndEvictLoader(StageCache cache) {
    StageCompiler.Outcome outcome = compileLoaderForm();
    StageCacheKey key = new StageCacheKey("loader-form", 1);
    cache.getOrCompile(key, () -> outcome, WAIT);
    for (int i = 0; i < 4; i++) {
      String text = "filler-loader" + i;
      cache.getOrCompile(new StageCacheKey(text, text.hashCode()), () -> outcome(text), WAIT);
    }
    assertTrue(!cache.contains(key));
    return new WeakReference<>(outcome.factory().type().getClassLoader());
  }

  private static RegionCompilation compileAndEvict(StageCache cache, ExpressionStageRegion region) {
    CodegenOptions options = CodegenOptions.defaults();
    RegionCompilation compilation = RegionCompilation.analyze(null, region);
    compilation.compile(cache, options);
    assertTrue(compilation.generated());
    for (int i = 0; i < 4; i++) {
      String text = "filler" + i;
      cache.getOrCompile(new StageCacheKey(text, i), () -> outcome(text), WAIT);
    }
    assertTrue(!cache.contains(compilation.key));
    return compilation;
  }
}
