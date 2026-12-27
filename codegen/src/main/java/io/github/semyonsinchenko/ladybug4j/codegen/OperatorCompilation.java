package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.OperatorFrame;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStage;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorStageBinding;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.AggregateStage;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.AggregateStep;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.KeyHashSchema;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.KeyHashStage;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeySchema;
import io.github.semyonsinchenko.ladybug4j.processor.sort.TopKStage;
import java.util.ArrayList;
import java.util.List;

/**
 * The code generation state of one operator's stages in one prepared statement: the lowered {@link
 * OperatorStageIR} of its keys and, for an aggregate sink, of each {@code DISTINCT} argument, or
 * for a top-k sink its {@link TopKIR}, and once compiled their cache status, sizes, times and the
 * worker stage factory. Each part is a small class of its own in the stage cache, so equal key
 * schemas share one class across operators and statements. Any failure leaves the operator
 * interpreted with the reason recorded; it never fails the statement.
 *
 * <p>Lifetime: one prepared statement; written under the statement's lock and read after the
 * bindings that publish it ({@code IMMUTABLE_PLAN} once compiled).
 */
final class OperatorCompilation {

  final int operatorId;

  /** The report's operator kind: {@code AGGREGATE}, {@code BUILD} or {@code PROBE}. */
  final String label;

  /** The key schema, or {@code null} for a top-k sink. */
  final KeyHashSchema schema;

  /** The top-k encode of a top-k sink, else {@code null}. */
  final TopKIR topK;

  /** The key stage, or {@code null} for a simple aggregate or a nested key. */
  final OperatorStageIR keys;

  /** Per aggregate, the argument stage of a {@code DISTINCT} aggregate, else {@code null}. */
  final List<OperatorStageIR> arguments;

  /**
   * The aggregate update, or {@code null} when the schema keeps the interpreted update or the
   * region feeding the sink carries it (fused arguments in eager and tiered mode).
   */
  AggregateUpdateIR update;

  /**
   * The region whose class computes this sink's fused arguments and updates it, or {@code null};
   * its fallback is the sink's.
   */
  RegionCompilation fusedRegion;

  /** The parts' compilations: the key stage first, then the arguments, in aggregate order. */
  private final List<Part> parts = new ArrayList<>();

  FallbackReason failure;
  String detail;
  OperatorStage.Factory factory;

  /** One compiled class of the operator. */
  static final class Part {
    final OperatorIR ir;
    StageCacheKey key;
    StageCache.Status cacheStatus;
    int classBytes;
    long renderNanos;
    long compileNanos;
    CompiledOperatorStage compiled;

    Part(OperatorIR ir) {
      this.ir = ir;
    }
  }

  private OperatorCompilation(OrderKeySchema orderKeys) {
    this.operatorId = orderKeys.operatorId();
    this.label = "TOPK";
    this.schema = null;
    this.keys = null;
    this.arguments = List.of();
    this.update = null;
    String reason = TopKIR.unsupported(orderKeys);
    this.topK = reason == null ? TopKIR.of(orderKeys) : null;
    if (topK != null) {
      parts.add(new Part(topK));
    } else {
      failure = FallbackReason.UNSUPPORTED_SCHEMA;
      detail = reason;
    }
  }

  private OperatorCompilation(KeyHashSchema schema, String label) {
    this.operatorId = schema.operatorId();
    this.label = label;
    this.schema = schema;
    this.topK = null;
    this.keys =
        schema.keys() == null || schema.keys().isEmpty()
            ? null
            : new OperatorStageIR(schema.kind(), schema.keys());
    List<OperatorStageIR> argumentStages = new ArrayList<>();
    for (KeyType argument : schema.distinctArguments()) {
      argumentStages.add(
          argument == null
              ? null
              : new OperatorStageIR(KeyHashSchema.Kind.GROUP_KEYS, List.of(argument)));
    }
    this.arguments = argumentStages;
    // An ungrouped aggregate (no keys) updates one entry per batch, which the interpreted batch
    // totals and vectorized extremes do faster than a per-row loop (measured); it runs
    // generated only inside a fused region's class, which computes its arguments.
    this.update =
        schema.kind() == KeyHashSchema.Kind.GROUP_KEYS
                && keys != null
                && !schema.aggregates().isEmpty()
                && AggregateUpdateIR.unsupported(schema.aggregates()) == null
            ? new AggregateUpdateIR(schema.aggregates())
            : null;
    if (keys != null) {
      parts.add(new Part(keys));
    }
    for (OperatorStageIR argument : arguments) {
      if (argument != null) {
        parts.add(new Part(argument));
      }
    }
    if (update != null) {
      parts.add(new Part(update));
    }
    if (schema.keys() == null) {
      failure = FallbackReason.UNSUPPORTED_SCHEMA;
      detail = "a nested key has no generated hash";
    } else if (schema.kind() == KeyHashSchema.Kind.GROUP_KEYS
        && keys != null
        && update == null
        && updates(schema)) {
      // An aggregate the update cannot generate keeps the whole sink interpreted, with its reason.
      failure = FallbackReason.UNSUPPORTED_SCHEMA;
      detail = AggregateUpdateIR.unsupported(schema.aggregates());
    }
  }

  /**
   * Makes this sink one unit with {@code region}, whose class computes its fused arguments: the
   * unit falls back with the region, and with {@code keepUpdate} false the sink drops its own
   * update part, as the region's class updates it on every batch.
   */
  void fuse(RegionCompilation region, boolean keepUpdate) {
    fusedRegion = region;
    if (!keepUpdate && update != null) {
      parts.removeIf(part -> part.ir == update);
      update = null;
    }
    if (!region.eligible()) {
      fallBackWith(region);
    }
  }

  /** Records the fused region's fallback as this unit's, before anything is compiled or bound. */
  void fallBackWith(RegionCompilation region) {
    if (failure != null || factory != null) {
      return;
    }
    failure = region.fallback() == null ? FallbackReason.COMPILE_FAILED : region.fallback();
    String regionDetail =
        region.analysisDetail != null ? region.analysisDetail : region.compileDetail;
    detail =
        "fused with region #"
            + region.region.operatorIds().getFirst()
            + (regionDetail == null ? "" : ": " + regionDetail);
  }

  /** The stage of {@code operator}, or {@code null} for an operator without one. */
  static OperatorCompilation analyze(PhysicalOperator operator) {
    OrderKeySchema orderKeys = OrderKeySchema.of(operator);
    if (orderKeys != null) {
      return new OperatorCompilation(orderKeys);
    }
    KeyHashSchema schema = KeyHashSchema.of(operator);
    if (schema == null) {
      return null;
    }
    OperatorCompilation compilation = of(schema);
    // A simple aggregate whose every aggregate keeps the interpreted update has nothing to
    // generate.
    return compilation.parts.isEmpty() && compilation.failure == null ? null : compilation;
  }

  /** Whether {@code schema} has an aggregate besides {@code DISTINCT} ones to update. */
  private static boolean updates(KeyHashSchema schema) {
    for (AggregateStep step : schema.aggregates()) {
      if (!step.distinct()) {
        return true;
      }
    }
    return false;
  }

  /** The stage of an operator with key schema {@code schema}. */
  static OperatorCompilation of(KeyHashSchema schema) {
    String label =
        switch (schema.kind()) {
          // A sink with group keys and no aggregate is a DISTINCT.
          case GROUP_KEYS ->
              schema.aggregates().isEmpty() && schema.keys() != null && !schema.keys().isEmpty()
                  ? "DISTINCT"
                  : "AGGREGATE";
          case JOIN_BUILD -> "BUILD";
          case JOIN_PROBE -> "PROBE";
        };
    return new OperatorCompilation(schema, label);
  }

  /** The compiled classes, key stage first. */
  List<Part> parts() {
    return parts;
  }

  /** Whether a worker stage factory is bound. */
  boolean generated() {
    return factory != null;
  }

  /** {@code GENERATED}, {@code NOT_COMPILED}, or the fallback reason. */
  String status() {
    if (factory != null) {
      return "GENERATED";
    }
    return failure == null ? "NOT_COMPILED" : failure.name();
  }

  /** The compile time of the parts this statement compiled. */
  long compileNanos() {
    long nanos = 0;
    for (Part part : parts) {
      nanos += part.compileNanos;
    }
    return nanos;
  }

  /** The options the parts were keyed and compiled under; verification wraps the bound stages. */
  private CodegenOptions options;

  /** Compiles or fetches every part and binds the worker stage factory; once. */
  void compile(StageCache cache, CodegenOptions options) {
    this.options = options;
    if (factory != null || failure != null) {
      return;
    }
    for (Part part : parts) {
      if (!compile(part, cache, options)) {
        return;
      }
    }
    try {
      factory = bind();
    } catch (RuntimeException bindFailure) {
      failure = FallbackReason.COMPILE_FAILED;
      detail = "binding the compiled class failed: " + bindFailure;
    }
  }

  private boolean compile(Part part, StageCache cache, CodegenOptions options) {
    part.key = StageCacheKey.of(part.ir, options);
    StageCache.Lookup lookup =
        cache.getOrCompile(
            part.key, () -> emitAndDefine(part.ir, part.key, options), options.compileTimeout());
    part.cacheStatus = lookup.status();
    if (lookup.status() == StageCache.Status.TIMEOUT) {
      failure = FallbackReason.COMPILE_TIMEOUT;
      detail = "waited " + options.compileTimeout() + " for a concurrent compilation";
      return false;
    }
    StageCompiler.Outcome outcome = lookup.outcome();
    part.classBytes = outcome.classBytes();
    if (lookup.status() == StageCache.Status.MISS) {
      part.renderNanos = outcome.renderNanos();
      part.compileNanos = outcome.compileNanos();
    }
    if (outcome.factory() == null) {
      failure = outcome.failure();
      detail = outcome.detail();
      return false;
    }
    part.compiled = outcome.factory().createOperator();
    return true;
  }

  /** Keys every part under {@code options}, for adaptive mode, which compiles in the background. */
  void keyParts(CodegenOptions options) {
    this.options = options;
    for (Part part : parts) {
      part.key = StageCacheKey.of(part.ir, options);
    }
  }

  /**
   * Records a part's finished compilation; returns whether it yielded a class. A failure leaves the
   * operator interpreted with its reason.
   */
  synchronized boolean record(Part part, StageCompiler.Outcome outcome, StageCache.Status status) {
    part.cacheStatus = status;
    part.classBytes = outcome.classBytes();
    part.renderNanos = outcome.renderNanos();
    part.compileNanos = outcome.compileNanos();
    if (outcome.factory() == null) {
      failure = outcome.failure();
      detail = outcome.detail();
      return false;
    }
    try {
      part.compiled = outcome.factory().createOperator();
      return true;
    } catch (RuntimeException bindFailure) {
      failure = FallbackReason.COMPILE_FAILED;
      detail = "binding the compiled class failed: " + bindFailure;
      return false;
    }
  }

  /** Binds the worker stage factory once every part has its class; returns it, or null. */
  synchronized OperatorStage.Factory bindParts() {
    for (Part part : parts) {
      if (part.compiled == null) {
        return null;
      }
    }
    try {
      factory = bind();
    } catch (RuntimeException bindFailure) {
      failure = FallbackReason.COMPILE_FAILED;
      detail = "binding the compiled class failed: " + bindFailure;
    }
    return factory;
  }

  /** Emits and defines {@code part}'s class; on a compile thread in adaptive mode. */
  static StageCompiler.Outcome emitAndDefine(Part part, CodegenOptions options) {
    return emitAndDefine(part.ir, part.key, options);
  }

  private static StageCompiler.Outcome emitAndDefine(
      OperatorIR ir, StageCacheKey key, CodegenOptions options) {
    StageCompiler.Outcome outcome =
        StageCompiler.compileOperator(ir, key.className(), options.maxMethodBytes());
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

  /** The worker factory over the compiled parts. */
  private OperatorStage.Factory bind() {
    // Verification mode and the injected wrong result wrap each part.
    boolean verify = options != null && options.verify();
    boolean fault =
        options != null && options.fault() == CodegenOptions.Fault.WRONG_OPERATOR_RESULT;
    String name = label + " #" + operatorId;
    if (topK != null) {
      CompiledOperatorStage compiled = parts.getFirst().compiled;
      TopKIR ir = topK;
      return worker -> {
        TopKStage stage = new GeneratedTopKStage(compiled, ir);
        return verify || fault ? new VerifyingTopKStage(stage, ir, name, verify, fault) : stage;
      };
    }
    if (schema.kind() != KeyHashSchema.Kind.GROUP_KEYS) {
      CompiledOperatorStage compiled = parts.getFirst().compiled;
      List<KeyType> keyTypes = keys.keys();
      return worker -> keyStage(compiled, keyTypes, name, verify, fault);
    }
    CompiledOperatorStage keyStage = keys == null ? null : parts.getFirst().compiled;
    List<KeyType> keyTypes = keys == null ? List.of() : keys.keys();
    CompiledOperatorStage[] argumentStages = new CompiledOperatorStage[arguments.size()];
    int next = keys == null ? 0 : 1;
    for (int a = 0; a < arguments.size(); a++) {
      if (arguments.get(a) != null) {
        argumentStages[a] = parts.get(next++).compiled;
      }
    }
    CompiledOperatorStage updateStage = update == null ? null : parts.get(next).compiled;
    List<AggregateStep> steps = schema.aggregates();
    List<OperatorStageIR> argumentIrs = arguments;
    return worker -> {
      KeyHashStage groupKeys =
          keyStage == null ? null : keyStage(keyStage, keyTypes, name, verify, fault);
      KeyHashStage[] argumentHashes = new KeyHashStage[argumentStages.length];
      for (int a = 0; a < argumentStages.length; a++) {
        if (argumentStages[a] != null) {
          argumentHashes[a] =
              keyStage(argumentStages[a], argumentIrs.get(a).keys(), name, verify, fault);
        }
      }
      return new GeneratedAggregateStage(
          groupKeys, argumentHashes, updateStage, steps, name, verify, fault);
    };
  }

  /** One worker's key hashing over {@code compiled}, wrapped in verification or the fault. */
  private static KeyHashStage keyStage(
      CompiledOperatorStage compiled,
      List<KeyType> keyTypes,
      String name,
      boolean verify,
      boolean fault) {
    KeyHashStage stage = GeneratedKeyHashStage.create(compiled, keyTypes.size());
    return verify || fault
        ? new VerifyingKeyHashStage(stage, keyTypes, name, verify, fault)
        : stage;
  }

  /**
   * One worker's aggregate stage: generated key and argument hashing, each a plain hash stage, and
   * the generated update over a frame it refreshes from the sink's entries once per batch.
   */
  private static final class GeneratedAggregateStage implements AggregateStage {
    private final KeyHashStage groupKeys;
    private final KeyHashStage[] arguments;
    private final CompiledOperatorStage update;
    private final List<AggregateStep> steps;
    private final OperatorFrame frame;
    private final String name;
    private final boolean verify;
    private final boolean fault;

    GeneratedAggregateStage(
        KeyHashStage groupKeys,
        KeyHashStage[] arguments,
        CompiledOperatorStage update,
        List<AggregateStep> steps,
        String name,
        boolean verify,
        boolean fault) {
      this.groupKeys = groupKeys;
      this.arguments = arguments;
      this.update = update;
      this.steps = steps;
      this.frame = new OperatorFrame(0, steps.size());
      this.name = name;
      this.verify = verify;
      this.fault = fault;
    }

    @Override
    public boolean verifies() {
      return verify && update != null;
    }

    @Override
    public RuntimeException verificationFailure(String detail) {
      return new CodegenVerificationException(name + ": " + detail);
    }

    @Override
    public KeyHashStage groupKeys() {
      return groupKeys;
    }

    @Override
    public KeyHashStage distinctArgument(int aggregate) {
      return arguments[aggregate];
    }

    @Override
    public boolean update(
        AggregateEntries entries,
        int count,
        VectorView[] views,
        int[][] positions,
        boolean[] perTuple,
        int[] selected,
        long[] multiplicities) {
      if (update == null) {
        return false;
      }
      fill(frame, entries, count, views, positions, perTuple, selected, multiplicities, List.of());
      if (fault) {
        perturb();
      }
      update.update(frame);
      raiseOverflow(frame, steps);
      return true;
    }

    /**
     * The injected wrong result: the first counting or summing aggregate weighs the batch once
     * more.
     */
    private void perturb() {
      for (int a = 0; a < steps.size(); a++) {
        AggregateStep step = steps.get(a);
        boolean weighed =
            switch (step.kind()) {
              case COUNT_STAR, COUNT, SUM, AVG -> true;
              case MIN, MAX, PLUGIN, COLLECT -> false;
            };
        if (!step.distinct() && weighed) {
          frame.multiplicity[a]++;
          return;
        }
      }
    }

    @Override
    public void close() {}
  }

  /**
   * Refreshes an update's {@code frame} for one batch from the sink's entries and arguments, as
   * {@link AggregateStage#update} receives them. An aggregate with {@code roots.get(a) >= 0} has a
   * fused argument: its view is not read, only its rows.
   */
  static void fill(
      OperatorFrame frame,
      AggregateEntries entries,
      int count,
      VectorView[] views,
      int[][] positions,
      boolean[] perTuple,
      int[] selected,
      long[] multiplicities,
      List<Integer> roots) {
    frame.count = count;
    frame.slots = entries.slots();
    frame.areas = entries.groupForStage(count);
    frame.byArea = entries.byArea();
    frame.areaEnds = entries.areaEnds();
    frame.rows = entries.rows();
    frame.regions = entries.regions();
    frame.bases = entries.bases();
    frame.capacities = entries.capacities();
    for (int a = 0; a < multiplicities.length; a++) {
      frame.multiplicity[a] = multiplicities[a];
      VectorView view = views[a];
      if (view == null) {
        continue;
      }
      int[] rows = positions[a];
      int rowCount = perTuple[a] ? selected[a] : count;
      frame.argPositions[a] = rows;
      frame.perTuple[a] = perTuple[a];
      frame.argSelected[a] = rowCount;
      if (!roots.isEmpty() && roots.get(a) >= 0) {
        // The region's frame holds the fused argument's inputs, bounded when it was refreshed.
        continue;
      }
      // Selection positions ascend, so the last is the largest row read (no pass per batch).
      int last = rowCount == 0 ? -1 : rows[rowCount - 1];
      if (last >= view.count()) {
        throw new IllegalStateException(
            "aggregate " + a + " row " + last + " is outside its view's " + view.count() + " rows");
      }
      frame.argData[a] = view.data();
      frame.argValidity[a] = view.validity();
      frame.argBase[a] = view.base();
      frame.argMayHaveNulls[a] = view.mayHaveNulls();
    }
    frame.clearFailures();
  }

  /** Throws the overflow of the lowest aggregate the update recorded one for, if any. */
  static void raiseOverflow(OperatorFrame frame, List<AggregateStep> steps) {
    for (int a = 0; a < steps.size(); a++) {
      if (frame.failedArea[a] >= 0) {
        throw overflow(frame, a, steps);
      }
    }
  }

  /** The interpreted updates' overflow for the frame's recorded failure; on the failure path. */
  private static AggregateOverflowException overflow(
      OperatorFrame failed, int aggregate, List<AggregateStep> steps) {
    if (failed.failedKind[aggregate] == 2) {
      return new AggregateOverflowException(
          "count overflow: "
              + failed.failedCount[aggregate]
              + " rows times multiplicity "
              + failed.failedAmount[aggregate]);
    }
    if (failed.failedKind[aggregate] == 1) {
      return new AggregateOverflowException(
          "count overflow: "
              + failed.failedCount[aggregate]
              + " plus "
              + failed.failedAmount[aggregate]
              + " exceeds the signed 64-bit range");
    }
    KeyType type = steps.get(aggregate).valueType();
    boolean unsigned =
        switch (type) {
          case UINT8, UINT16, UINT32, UINT64, UINT128 -> true;
          case INT8, INT16, INT32, INT64, INT128, FLOAT, DOUBLE -> false;
          case BOOL, STRING, INTERNAL_ID, INTERVAL ->
              throw new IllegalStateException("no sum over " + type);
        };
    return new AggregateOverflowException(
        unsigned ? AggregateOverflowException.UINT128_ADD : AggregateOverflowException.INT128_ADD);
  }

  /** The binding of a compiled stage in eager and tiered mode: fixed, never timed. */
  record Fixed(OperatorStage.Factory current) implements OperatorStageBinding {

    @Override
    public boolean timed() {
      return false;
    }

    @Override
    public long nanoTime() {
      return 0;
    }

    @Override
    public void addInterpreted(long nanos, long batches, ExecutionContext execution) {}
  }
}
