package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.MeasuredStageBinding;
import io.github.semyonsinchenko.ladybug4j.processor.PathChoice;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanPredicateStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The adaptive binding of one predicate stage of a scan in one prepared statement. The stage's
 * compilation state, published class, demand record and path choice are an {@link AdaptiveRegion}
 * of the stage's compilation, so a predicate stage compiles on the region trigger: the interpreted
 * time its workers report adds to the record of its stage cache key, and once the key's total
 * reaches the adaptive budget one background request is made. The published class starts cold and
 * warms on claimed morsels as an operator stage does ({@link AdaptiveOperator}), within a quarter
 * of the binding's interpreted time; warm morsels feed the measured path choice per input row.
 *
 * <p>Lifetime: one prepared statement; shared by every worker and execution of the statement
 * (thread-safe).
 */
final class AdaptiveScanPredicate implements MeasuredStageBinding<ScanPredicateStage> {

  private final AdaptiveRegion region;
  private final CompileService service;
  private final LongSupplier clock;
  private final long budgetNanos;
  // The factory over the region's published stage, created once per published stage.
  private volatile Published published;
  // The interpreted time this binding measured, which bounds its cold morsels' extra time.
  private final AtomicLong interpretedNanos = new AtomicLong();
  private final AtomicBoolean coldClaim = new AtomicBoolean();
  private final AtomicLong coldExtraNanos = new AtomicLong();

  private record Published(GeneratedRegionStage stage, ScanPredicateStage.Factory factory) {}

  AdaptiveScanPredicate(AdaptiveRegion region, CompileService service, CodegenOptions options) {
    this.region = region;
    this.service = service;
    this.clock = service.clock();
    this.budgetNanos = options.adaptiveTimeBudget().toNanos();
  }

  /** The compile state of the stage, its status source and compile target. */
  AdaptiveRegion region() {
    return region;
  }

  @Override
  public ScanPredicateStage.Factory current() {
    GeneratedRegionStage stage = region.published();
    if (stage == null) {
      return null;
    }
    Published current = published;
    if (current == null || current.stage != stage) {
      current = new Published(stage, GeneratedScanPredicate.factory(stage));
      published = current;
    }
    return current.factory;
  }

  @Override
  public boolean timed() {
    return region.published() == null;
  }

  @Override
  public long nanoTime() {
    return clock.getAsLong();
  }

  @Override
  public void addInterpreted(long nanos, long batches, ExecutionContext execution) {
    interpretedNanos.addAndGet(nanos);
    region.addBatches(batches);
    if (region.addNanos(nanos) >= budgetNanos && region.published() == null) {
      region.request(service, execution);
    }
  }

  @Override
  public PathChoice choice() {
    return region.demand().forced() ? null : region.choice();
  }

  @Override
  public boolean warm() {
    StageDemand.Record demand = region.demand();
    return demand.forced() || demand.warm();
  }

  @Override
  public boolean claimCold() {
    if (coldExtraNanos.get() > AdaptiveOperator.COLD_SHARE * interpretedNanos.get()) {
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
    region.demand().recordWarmUp(runs, Math.max(1, rows / calls), nanos, false, clock.getAsLong());
  }
}
