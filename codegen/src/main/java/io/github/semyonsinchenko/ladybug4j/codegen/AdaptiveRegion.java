package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStatusSource;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The shared adaptive state of one eligible region of one prepared statement: the stage cache key,
 * the demand record its key shares with every other statement's region of that key (batches and
 * interpreted time over all their executions), the compilation state machine, and the published
 * compiled stage.
 *
 * <p>A worker adds its local batch deltas at most once per morsel or per 1 024 batches. When the
 * accumulated count reaches the threshold, exactly one request is made through the database's
 * {@link CompileService}; the compare-and-set on {@link #state} makes the request single. The
 * compile service publishes the generated stage from its own thread with a volatile write, and each
 * worker reads it at most once per morsel.
 *
 * <p>Lifetime: one prepared statement; shared by every worker and execution of the statement
 * ({@code IMMUTABLE_PLAN} for the plan data, thread-safe for the state).
 */
final class AdaptiveRegion implements RegionStatusSource, CompileTarget {

  /** The compilation state of an adaptive region. */
  enum State {
    IDLE,
    REQUESTED,
    COMPILING,
    GENERATED,
    FAILED,
    QUEUE_FULL
  }

  final RegionCompilation compilation;
  private final CodegenOptions options;
  private final StageDemand.Record demand;
  private final AtomicInteger state = new AtomicInteger(State.IDLE.ordinal());
  private volatile GeneratedRegionStage published;
  private volatile long compileNanos;
  private volatile long queueWaitNanos;

  AdaptiveRegion(RegionCompilation compilation, CodegenOptions options) {
    this(compilation, options, new StageDemand.Record());
  }

  /** A region whose interpreted demand adds to the shared {@code demand} record of its key. */
  AdaptiveRegion(RegionCompilation compilation, CodegenOptions options, StageDemand.Record demand) {
    this.compilation = compilation;
    this.options = options;
    this.demand = demand;
  }

  /** The stage cache key of the region; computed at prepare. */
  @Override
  public StageCacheKey key() {
    return compilation.key;
  }

  /** The generated stage published by the compile service, or {@code null} while interpreted. */
  GeneratedRegionStage published() {
    return published;
  }

  /** The current state. */
  State state() {
    return State.values()[state.get()];
  }

  /**
   * The evaluated-batch count accumulated by every region with this region's key, over every
   * execution of their statements.
   */
  long batches() {
    return demand.batches();
  }

  /** Adds the worker's unreported batch delta and returns the new count. */
  long addBatches(long delta) {
    return demand.addBatches(delta);
  }

  /** The measured interpreted time accumulated by every region with this region's key. */
  long nanos() {
    return demand.nanos();
  }

  /** Adds the worker's unreported time delta and returns the new total. */
  long addNanos(long delta) {
    return demand.addNanos(delta);
  }

  /** The demand record of the region's key, shared with every region of that key. */
  StageDemand.Record demand() {
    return demand;
  }

  /** Index of the interpreted path in the path averages. */
  static final int INTERPRETED = 0;

  /** Index of the generated path in the path averages. */
  static final int GENERATED = 1;

  // Decaying sums of measured time and input rows per path. Each flush multiplies the path's sums
  // by DECAY first, so the average follows a changed selectivity or a deoptimized stage.
  private static final double DECAY = 0.9;
  private final double[] pathNanos = new double[2];
  private final double[] pathRows = new double[2];
  // Read by every worker at every morsel boundary without the lock.
  private volatile double interpretedAverage = Double.NaN;
  private volatile double generatedAverage = Double.NaN;

  /** Adds a worker's measured time and input rows on {@code path} since its last flush. */
  synchronized void addPath(int path, long nanos, long rows) {
    if (rows <= 0) {
      return;
    }
    pathNanos[path] = pathNanos[path] * DECAY + nanos;
    pathRows[path] = pathRows[path] * DECAY + rows;
    double average = pathNanos[path] / pathRows[path];
    if (path == INTERPRETED) {
      interpretedAverage = average;
    } else {
      generatedAverage = average;
    }
  }

  /** The decaying average nanoseconds per input row of {@code path}, or NaN before any sample. */
  double average(int path) {
    return path == INTERPRETED ? interpretedAverage : generatedAverage;
  }

  /** Resets the counts after a rejected request, so the next request waits another budget. */
  void resetBatches() {
    demand.reset();
  }

  /**
   * Requests compilation once, by a compare-and-set from {@code IDLE} or {@code QUEUE_FULL} to
   * {@code REQUESTED}. A concurrent or already finished request does nothing.
   */
  void request(CompileService service, ExecutionContext execution) {
    while (true) {
      int current = state.get();
      if (current != State.IDLE.ordinal() && current != State.QUEUE_FULL.ordinal()) {
        return;
      }
      if (state.compareAndSet(current, State.REQUESTED.ordinal())) {
        service.request(this, execution);
        return;
      }
    }
  }

  /** A request without an execution context; for tests. */
  void request(CompileService service, long executionId) {
    while (true) {
      int current = state.get();
      if (current != State.IDLE.ordinal() && current != State.QUEUE_FULL.ordinal()) {
        return;
      }
      if (state.compareAndSet(current, State.REQUESTED.ordinal())) {
        service.request(this, executionId);
        return;
      }
    }
  }

  /** A worker observes the compilation start; called by the service's task under its lock. */
  @Override
  public void compiling() {
    state.compareAndSet(State.REQUESTED.ordinal(), State.COMPILING.ordinal());
  }

  /**
   * Publishes a finished compilation: binds it to this region's constants and makes the stage
   * visible to every worker with a volatile write, or records the fallback. Called by the compile
   * service's completion path, once per request.
   */
  @Override
  public void finished(
      StageCompiler.Outcome outcome, long queueWaitNanos, StageCache.Status status) {
    this.queueWaitNanos = queueWaitNanos;
    boolean bound = compilation.bind(outcome, options, status, queueWaitNanos);
    this.compileNanos = compilation.compileNanos;
    if (bound && status != StageCache.Status.HIT) {
      demand.newClass();
    }
    if (bound) {
      published = compilation.stage;
      state.set(State.GENERATED.ordinal());
    } else {
      state.set(State.FAILED.ordinal());
    }
  }

  /** A rejected request (full queue): the region stays interpreted and may request again later. */
  @Override
  public void rejected() {
    resetBatches();
    state.set(State.QUEUE_FULL.ordinal());
  }

  /** A cancelled request: the region returns to {@code IDLE} with its count kept. */
  @Override
  public void cancelledRequest() {
    state.set(State.IDLE.ordinal());
  }

  @Override
  public StageCompiler.Outcome emitAndDefine(CodegenOptions options) {
    return compilation.emitAndDefine(options);
  }

  @Override
  public void describe(RegionCompileEvent event) {
    event.pipelineId = compilation.pipeline == null ? -1 : compilation.pipeline.id();
    event.firstOperatorId = compilation.region.operatorIds().getFirst();
    event.generated = compilation.generated();
    event.fallbackReason = compilation.fallback() == null ? null : compilation.fallback().name();
    event.renderNanos = compilation.renderNanos;
    event.compileNanos = compilation.compileNanos;
    event.classBytes = compilation.classBytes;
  }

  @Override
  public String status() {
    return switch (state()) {
      case IDLE -> "NOT_COMPILED";
      case REQUESTED -> "REQUESTED";
      case COMPILING -> "COMPILING";
      case GENERATED -> "GENERATED";
      case QUEUE_FULL -> "QUEUE_FULL";
      case FAILED ->
          compilation.fallback() == null ? "COMPILE_FAILED" : compilation.fallback().name();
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
}
