package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStage;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStageBinding;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStatusSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The adaptive binding of one operator's generated stage in one prepared statement: the measured
 * interpreted time its workers report, summed over every execution of the statement, and once it
 * reaches the adaptive budget one background request per class of the stage through the database's
 * {@link CompileService}. When every class compiled, the worker stage factory is published with a
 * volatile write, and workers adopt it at their next morsel boundary. A stage whose classes are all
 * cached starts generated.
 *
 * <p>Lifetime: one prepared statement; shared by every worker and execution of the statement
 * (thread-safe).
 */
final class AdaptiveOperator implements OperatorStageBinding, RegionStatusSource {

  private enum State {
    IDLE,
    REQUESTED,
    GENERATED,
    FAILED,
    QUEUE_FULL
  }

  private final OperatorCompilation compilation;
  private final CompileService service;
  private final CodegenOptions options;
  private final LongSupplier clock;
  private final long budgetNanos;
  private final List<Part> parts = new ArrayList<>();
  private final AtomicLong nanos = new AtomicLong();
  private final AtomicInteger state = new AtomicInteger(State.IDLE.ordinal());
  private final AtomicInteger pending = new AtomicInteger();
  private volatile OperatorStage.Factory published;
  private volatile long compileNanos;
  private volatile long queueWaitNanos;
  private final StageDemand demand;

  // Per path, decaying sums of timed nanos and batches; the averages are read without the lock.
  private static final double DECAY = 0.9;
  private final double[] pathNanos = new double[2];
  private final double[] pathBatches = new double[2];
  private volatile double interpretedAverage = Double.NaN;
  private volatile double generatedAverage = Double.NaN;
  private final AtomicLong morsels = new AtomicLong();

  AdaptiveOperator(
      OperatorCompilation compilation,
      CompileService service,
      StageCache cache,
      CodegenOptions options,
      StageDemand demand) {
    this.compilation = compilation;
    this.demand = demand;
    this.service = service;
    this.options = options;
    this.clock = service.clock();
    this.budgetNanos = options.adaptiveTimeBudget().toNanos();
    compilation.keyParts(options);
    boolean cached = true;
    for (OperatorCompilation.Part part : compilation.parts()) {
      parts.add(new Part(part));
      StageCompiler.Outcome hit = cache.peek(part.key);
      cached &= hit != null && compilation.record(part, hit, StageCache.Status.HIT);
    }
    if (cached) {
      OperatorStage.Factory factory = compilation.bindParts();
      if (factory != null) {
        published = factory;
        state.set(State.GENERATED.ordinal());
      }
    }
  }

  @Override
  public OperatorStage.Factory current() {
    return published;
  }

  @Override
  public boolean timed() {
    return published == null;
  }

  @Override
  public boolean measured() {
    return demand == null || !demand.forcesGenerated();
  }

  @Override
  public long nextMorsel() {
    return morsels.incrementAndGet();
  }

  @Override
  public synchronized void addPath(int path, long nanos, long batches) {
    if (batches <= 0) {
      return;
    }
    pathNanos[path] = pathNanos[path] * DECAY + nanos;
    pathBatches[path] = pathBatches[path] * DECAY + batches;
    double average = pathNanos[path] / pathBatches[path];
    if (path == INTERPRETED) {
      interpretedAverage = average;
    } else {
      generatedAverage = average;
    }
  }

  @Override
  public double average(int path) {
    return path == INTERPRETED ? interpretedAverage : generatedAverage;
  }

  @Override
  public long nanoTime() {
    return clock.getAsLong();
  }

  @Override
  public void addInterpreted(long nanos, long batches, ExecutionContext execution) {
    if (this.nanos.addAndGet(nanos) < budgetNanos) {
      return;
    }
    while (true) {
      int current = state.get();
      if (current != State.IDLE.ordinal() && current != State.QUEUE_FULL.ordinal()) {
        return;
      }
      if (state.compareAndSet(current, State.REQUESTED.ordinal())) {
        break;
      }
    }
    pending.set(parts.size());
    for (Part part : parts) {
      service.request(part, execution);
    }
  }

  /** A part finished: once every part did, publish the stage or record the failure. */
  private void partDone(boolean compiled) {
    if (!compiled && state.compareAndSet(State.REQUESTED.ordinal(), State.FAILED.ordinal())) {
      return;
    }
    if (pending.decrementAndGet() == 0 && state.get() == State.REQUESTED.ordinal()) {
      OperatorStage.Factory factory = compilation.bindParts();
      if (factory == null) {
        state.set(State.FAILED.ordinal());
        return;
      }
      published = factory;
      state.set(State.GENERATED.ordinal());
    }
  }

  @Override
  public String status() {
    return switch (State.values()[state.get()]) {
      case IDLE -> "NOT_COMPILED";
      case REQUESTED -> "REQUESTED";
      case GENERATED -> "GENERATED";
      case QUEUE_FULL -> "QUEUE_FULL";
      case FAILED -> compilation.failure == null ? "COMPILE_FAILED" : compilation.failure.name();
    };
  }

  @Override
  public long compileNanos() {
    return compileNanos;
  }

  @Override
  public long queueWaitNanos() {
    return queueWaitNanos;
  }

  /** One class of the operator's stage, as the compile service sees it. */
  private final class Part implements CompileTarget {
    private final OperatorCompilation.Part part;

    Part(OperatorCompilation.Part part) {
      this.part = part;
    }

    @Override
    public StageCacheKey key() {
      return part.key;
    }

    @Override
    public void compiling() {}

    @Override
    public StageCompiler.Outcome emitAndDefine(CodegenOptions ignored) {
      return OperatorCompilation.emitAndDefine(part, options);
    }

    @Override
    public void finished(
        StageCompiler.Outcome outcome, long queueWaitNanos, StageCache.Status status) {
      boolean compiled = compilation.record(part, outcome, status);
      synchronized (AdaptiveOperator.this) {
        AdaptiveOperator.this.compileNanos += outcome.compileNanos();
        AdaptiveOperator.this.queueWaitNanos =
            Math.max(AdaptiveOperator.this.queueWaitNanos, queueWaitNanos);
      }
      partDone(compiled);
    }

    @Override
    public void rejected() {
      nanos.set(0);
      state.set(State.QUEUE_FULL.ordinal());
    }

    @Override
    public void cancelledRequest() {
      state.compareAndSet(State.REQUESTED.ordinal(), State.IDLE.ordinal());
    }

    @Override
    public void describe(RegionCompileEvent event) {
      event.pipelineId = -1;
      event.firstOperatorId = compilation.operatorId;
      event.generated = part.compiled != null;
      event.fallbackReason = compilation.failure == null ? null : compilation.failure.name();
      event.renderNanos = part.renderNanos;
      event.compileNanos = part.compileNanos;
      event.classBytes = part.classBytes;
    }
  }
}
