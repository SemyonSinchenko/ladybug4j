package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import java.util.ArrayList;
import java.util.List;

/**
 * One region of a prepared statement: its lowering, classification, and partition, made at prepare,
 * and its compilation and binding, made once when the statement's mode compiles. A region that
 * cannot be generated keeps its fallback reason and runs on its scalar evaluators.
 *
 * <p>Lifetime: one prepared statement; the compile fields are written once under the statement's
 * lock and published to executions through the statement's volatile bindings.
 */
final class RegionCompilation {

  final Pipeline pipeline;
  final ExpressionStageRegion region;
  final StageIR ir;
  final List<Capabilities.Classification> classes;
  final Partition partition;
  final FallbackReason analysisFailure;
  final String analysisDetail;

  /**
   * The fused arguments of the aggregate sink the region feeds, or {@code null}: the region's class
   * then also updates the sink. Set whenever the region's IR has fusable arguments, also for a
   * region that falls back, whose fallback then covers the sink's stage.
   */
  final FusedArguments fused;

  StageCacheKey key;
  StageCache.Status cacheStatus;
  FallbackReason compileFailure;
  String compileDetail;
  CompiledStageFactory factory;
  GeneratedRegionStage stage;
  long renderNanos;
  long compileNanos;
  long queueWaitNanos;
  int classBytes;

  private RegionCompilation(
      Pipeline pipeline,
      ExpressionStageRegion region,
      StageIR ir,
      List<Capabilities.Classification> classes,
      Partition partition,
      FallbackReason analysisFailure,
      String analysisDetail,
      FusedArguments fused) {
    this.pipeline = pipeline;
    this.region = region;
    this.ir = ir;
    this.classes = classes;
    this.partition = partition;
    this.analysisFailure = analysisFailure;
    this.analysisDetail = analysisDetail;
    this.fused = fused;
  }

  /** Lowers, classifies, and partitions {@code region}, without fused arguments; never compiles. */
  static RegionCompilation analyze(Pipeline pipeline, ExpressionStageRegion region) {
    return analyze(pipeline, region, false);
  }

  /**
   * Lowers, classifies, and partitions {@code region}, with {@code fuse} the arguments of the
   * aggregate sink it feeds; never compiles.
   */
  static RegionCompilation analyze(Pipeline pipeline, ExpressionStageRegion region, boolean fuse) {
    StageIR ir;
    try {
      ir = StageIRBuilder.build(region);
    } catch (IllegalStateException invalid) {
      return new RegionCompilation(
          pipeline,
          region,
          null,
          List.of(),
          null,
          FallbackReason.INELIGIBLE,
          invalid.getMessage(),
          null);
    }
    FusedArguments fused = fuse ? FusedArguments.analyze(pipeline, region, ir) : null;
    if (ir.events().isEmpty()) {
      return new RegionCompilation(
          pipeline,
          region,
          ir,
          List.of(),
          null,
          FallbackReason.EMPTY,
          "no expression is evaluated; the operators pass batches through",
          fused);
    }
    List<Capabilities.Classification> classes = Capabilities.classify(ir);
    for (StageIR.Node node : ir.nodes()) {
      Capabilities.Classification classification = classes.get(node.id());
      if (!classification.nodeClass().supported()) {
        return new RegionCompilation(
            pipeline,
            region,
            ir,
            classes,
            null,
            classification.nodeClass() == NodeClass.SIDE_EFFECT
                ? FallbackReason.SIDE_EFFECT
                : FallbackReason.UNSUPPORTED_NODE,
            StageIR.name(node) + ": " + classification.reason(),
            fused);
      }
    }
    Partition partition =
        fused == null
            ? Partition.of(ir, classes, CodegenOptions.MAX_NODES_PER_RUN)
            : Partition.of(
                ir, classes, CodegenOptions.MAX_NODES_PER_RUN, fused.nodes(), fused.outputs());
    if (partition.ineligible() != null) {
      return new RegionCompilation(
          pipeline,
          region,
          ir,
          classes,
          partition,
          FallbackReason.INELIGIBLE,
          partition.ineligible(),
          fused);
    }
    return new RegionCompilation(pipeline, region, ir, classes, partition, null, null, fused);
  }

  /** Whether the region's nodes and shape allow a generated stage. */
  boolean eligible() {
    return analysisFailure == null;
  }

  /** Whether the region runs generated. */
  boolean generated() {
    return stage != null;
  }

  /** The fallback reason, or {@code null} when generated or not compiled yet. */
  FallbackReason fallback() {
    return analysisFailure != null ? analysisFailure : compileFailure;
  }

  /**
   * Compiles or fetches the region's class and binds it to the statement's constants. Rendering
   * happens only on a cache miss. Any failure, including one while rendering or binding, records
   * its reason and leaves the region scalar; it never fails the statement. Each request emits one
   * JFR region-compile event.
   */
  void compile(StageCache cache, CodegenOptions options) {
    if (!eligible() || stage != null || compileFailure != null) {
      return;
    }
    RegionCompileEvent event = PlatformSupport.JFR ? new RegionCompileEvent() : null;
    if (event != null) {
      event.begin();
    }
    try {
      lookUpAndBind(cache, options);
    } finally {
      if (event != null) {
        event.end();
      }
      if (event != null && event.shouldCommit()) {
        // A region compiled outside a mapped pipeline (CodegenBackend.compile) has none.
        event.pipelineId = pipeline == null ? -1 : pipeline.id();
        event.firstOperatorId = region.operatorIds().getFirst();
        event.cacheStatus = cacheStatus == null ? null : cacheStatus.name();
        event.generated = generated();
        event.fallbackReason = fallback() == null ? null : fallback().name();
        event.renderNanos = renderNanos;
        event.compileNanos = compileNanos;
        event.classBytes = classBytes;
        event.commit();
      }
    }
  }

  private void lookUpAndBind(StageCache cache, CodegenOptions options) {
    key = key(options);
    StageCache.Lookup lookup =
        cache.getOrCompile(key, () -> emitAndDefine(options), options.compileTimeout());
    cacheStatus = lookup.status();
    if (lookup.status() == StageCache.Status.TIMEOUT) {
      compileFailure = FallbackReason.COMPILE_TIMEOUT;
      compileDetail = "waited " + options.compileTimeout() + " for a concurrent compilation";
      return;
    }
    StageCompiler.Outcome outcome = lookup.outcome();
    classBytes = outcome.classBytes();
    if (lookup.status() == StageCache.Status.MISS) {
      renderNanos = outcome.renderNanos();
      compileNanos = outcome.compileNanos();
    }
    if (outcome.factory() == null) {
      compileFailure = outcome.failure();
      compileDetail = outcome.detail();
      return;
    }
    try {
      stage = bindStage(outcome.factory(), options);
      factory = outcome.factory();
    } catch (RuntimeException failure) {
      compileFailure = FallbackReason.COMPILE_FAILED;
      compileDetail = "binding the compiled class failed: " + failure;
    }
  }

  /**
   * Binds an outcome a background compilation produced, as {@link #compile} does for a synchronous
   * one. Returns whether a generated stage is bound; any failure is recorded and leaves the region
   * on its scalar evaluators.
   */
  boolean bind(
      StageCompiler.Outcome outcome,
      CodegenOptions options,
      StageCache.Status lookupStatus,
      long queueWaitNanos) {
    this.queueWaitNanos = queueWaitNanos;
    this.cacheStatus = lookupStatus;
    this.classBytes = outcome.classBytes();
    this.renderNanos = outcome.renderNanos();
    this.compileNanos = outcome.compileNanos();
    if (outcome.factory() == null) {
      compileFailure = outcome.failure();
      compileDetail = outcome.detail();
      return false;
    }
    try {
      stage = bindStage(outcome.factory(), options);
      factory = outcome.factory();
      return true;
    } catch (RuntimeException failure) {
      compileFailure = FallbackReason.COMPILE_FAILED;
      compileDetail = "binding the compiled class failed: " + failure;
      return false;
    }
  }

  /** The region's stage cache key under {@code options}, its fused update included. */
  StageCacheKey key(CodegenOptions options) {
    return StageCacheKey.of(ir, fused, options);
  }

  /** The cache-miss work: emits and defines the class, or injects a compile failure. */
  StageCompiler.Outcome emitAndDefine(CodegenOptions options) {
    StageCompiler.Outcome outcome =
        StageCompiler.compile(
            ir,
            this::partition,
            fused,
            key.className(),
            options.maxMethodBytes(),
            // Without the Vector API module no stage may reference VectorFlavors.
            PlatformSupport.VECTOR_API && options.fault() != CodegenOptions.Fault.SCALAR_FLAVORS);
    if (options.fault() == CodegenOptions.Fault.COMPILE_FAILURE) {
      return StageCompiler.Outcome.failed(
          FallbackReason.COMPILE_FAILED,
          "injected compile failure",
          outcome.classBytes(),
          outcome.renderNanos(),
          outcome.compileNanos());
    }
    return outcome;
  }

  /**
   * The compiled class bound to the statement's constants, and, for a region with parameter slots,
   * to each execution's constants.
   */
  private GeneratedRegionStage bindStage(
      CompiledStageFactory compiledFactory, CodegenOptions options) {
    boolean dropping = options.fault() == CodegenOptions.Fault.WRONG_RESULT;
    java.util.function.Function<StageConstants, CompiledStage> instances =
        constants -> {
          CompiledStage instance = compiledFactory.create(constants);
          return dropping ? new DroppingStage(instance) : instance;
        };
    return new GeneratedRegionStage(
        ir,
        partition(compiledFactory.nodesPerRun()),
        fused,
        instances.apply(constants(ir)),
        instances);
  }

  /**
   * The region's partition with at most {@code nodesPerRun} nodes per run: the analyzed one at the
   * default cap, else a new one over the same IR, classes and fused arguments.
   */
  Partition partition(int nodesPerRun) {
    if (nodesPerRun == CodegenOptions.MAX_NODES_PER_RUN) {
      return partition;
    }
    return fused == null
        ? Partition.of(ir, classes, nodesPerRun)
        : Partition.of(ir, classes, nodesPerRun, fused.nodes(), fused.outputs());
  }

  /** The constants of {@code ir}'s slots; a parameter slot is null until an execution fills it. */
  static StageConstants constants(StageIR ir) {
    List<Object> values = new ArrayList<>(ir.slots().size());
    for (StageIR.Slot slot : ir.slots()) {
      values.add(slot.value());
    }
    return new StageConstants(values);
  }

  /**
   * The injected wrong result: drops the first surviving row of every refined domain 0 batch; a
   * fused class's update passes through.
   */
  private record DroppingStage(CompiledStage delegate)
      implements CompiledStage, CompiledOperatorStage {

    @Override
    public boolean update(io.github.semyonsinchenko.ladybug4j.codegen.runtime.OperatorFrame frame) {
      return ((CompiledOperatorStage) delegate).update(frame);
    }

    @Override
    public boolean run(StageFrame frame) {
      boolean passed = delegate.run(frame);
      if (passed && frame.mask.length > 0) {
        long[] mask = frame.mask[0];
        for (int w = 0; w < mask.length; w++) {
          if (mask[w] != 0) {
            mask[w] &= mask[w] - 1;
            break;
          }
        }
      }
      return passed;
    }
  }
}
