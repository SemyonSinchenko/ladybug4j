package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStage;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStageBinding;
import io.github.semyonsinchenko.ladybug4j.processor.PathChoice;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStatusSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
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

  private final PathChoice choice;

  /**
   * The share of the binding's interpreted time that the extra time of cold morsels may reach, as
   * for the foreground warm-up of regions.
   */
  static final double COLD_SHARE = AdaptiveRegionState.WARM_SHARE;

  // Warm-up of a cold stage: one claimed morsel at a time, and the extra time spent so far.
  private final AtomicBoolean coldClaim = new AtomicBoolean();
  private final AtomicLong coldExtraNanos = new AtomicLong();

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
    long prior = 0;
    for (OperatorCompilation.Part part : compilation.parts()) {
      Part bound = new Part(part);
      parts.add(bound);
      // A part whose key reached the budget in an earlier process requests at the first flush.
      prior = Math.max(prior, bound.record.nanos());
      StageCompiler.Outcome hit = cache.peek(part.key);
      cached &= hit != null && compilation.record(part, hit, StageCache.Status.HIT);
    }
    nanos.set(prior);
    // The parts compile and switch together, so the first part's record keeps the choice's prior.
    choice = parts.isEmpty() ? new PathChoice() : parts.getFirst().record.newChoice();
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
  public boolean warm() {
    if (demand == null || demand.forcesGenerated()) {
      return true;
    }
    for (Part part : parts) {
      if (!part.record.warm()) {
        return false;
      }
    }
    return true;
  }

  @Override
  public boolean claimCold() {
    if (coldExtraNanos.get() > COLD_SHARE * nanos.get()) {
      return false;
    }
    return coldClaim.compareAndSet(false, true);
  }

  @Override
  public void releaseCold() {
    coldClaim.set(false);
  }

  @Override
  public void addCold(long nanos, long extraNanos, long calls, long rows) {
    coldExtraNanos.addAndGet(extraNanos);
    if (calls <= 0 || rows <= 0) {
      return;
    }
    // One quantum per flush: the calls into the stage over their mean rows per call.
    int runs = (int) Math.min(Integer.MAX_VALUE, calls);
    long rowsPerCall = Math.max(1, rows / calls);
    long now = clock.getAsLong();
    for (Part part : parts) {
      part.record.recordWarmUp(runs, rowsPerCall, nanos, false, now);
    }
  }

  @Override
  public PathChoice choice() {
    return demand == null || !demand.forcesGenerated() ? choice : null;
  }

  @Override
  public long nanoTime() {
    return clock.getAsLong();
  }

  @Override
  public void addInterpreted(long nanos, long batches, ExecutionContext execution) {
    // Each part's record keeps its key's demand for the stage profile.
    for (Part part : parts) {
      part.record.addNanos(nanos);
    }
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
    // The warm state of this part's class, shared with every binding of its key.
    private final StageDemand.Record record;

    Part(OperatorCompilation.Part part) {
      this.part = part;
      this.record = demand == null ? new StageDemand.Record() : demand.of(part.key);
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
      if (compiled && status != StageCache.Status.HIT) {
        record.newClass();
      }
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
