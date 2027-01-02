package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStage;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * A compiled region bound for execution: the stage IR and partition, the compiled stage bound to
 * the statement's constants, and the fallible nodes the deferred first-error protocol indexes. Each
 * worker creates its own {@link GeneratedRegionState} from it.
 *
 * <p>A region with parameter slots binds a stage instance per worker of each execution instead: the
 * statement's constants with the parameter slots filled from the execution's values, over the same
 * compiled class. A region without parameters shares its statement-level instance.
 *
 * <p>Lifetime: shared read-only by every worker of every execution of its prepared statement
 * ({@code IMMUTABLE_PLAN}).
 */
final class GeneratedRegionStage implements RegionStage {

  final StageIR ir;
  final Partition partition;

  /** The fused arguments of the aggregate sink the class also updates, or null. */
  final FusedArguments fused;

  final CompiledStage stage;

  /** Binds an instance of the compiled class to constants; used only for parameter regions. */
  private final Function<StageConstants, CompiledStage> instances;

  private final boolean hasParameters;

  /** The fallible node IDs in scalar evaluation order; index {@code k} is fail slot {@code k}. */
  final int[] fallibleNodes;

  GeneratedRegionStage(StageIR ir, Partition partition, CompiledStage stage) {
    this(ir, partition, null, stage, constants -> stage);
  }

  /**
   * {@code stage} is bound to the statement's constants; {@code instances} binds the compiled class
   * to the constants of one execution.
   */
  GeneratedRegionStage(
      StageIR ir,
      Partition partition,
      FusedArguments fused,
      CompiledStage stage,
      Function<StageConstants, CompiledStage> instances) {
    this.ir = ir;
    this.partition = partition;
    this.fused = fused;
    this.stage = stage;
    this.instances = instances;
    boolean parameters = false;
    for (StageIR.Slot slot : ir.slots()) {
      parameters |= slot.isParameter();
    }
    this.hasParameters = parameters;
    List<Integer> fallible = new ArrayList<>();
    for (StageIR.Node node : ir.nodes()) {
      if (node.fallible()) {
        fallible.add(node.id());
      }
    }
    this.fallibleNodes = fallible.stream().mapToInt(Integer::intValue).toArray();
  }

  /**
   * The slot values of one execution: the statement's constants, with every parameter slot holding
   * its parameter's value.
   */
  List<Object> slotValues(ExecutionParameters parameters) {
    List<Object> values = new ArrayList<>(ir.slots().size());
    for (StageIR.Slot slot : ir.slots()) {
      values.add(
          slot.isParameter() ? parameters.value(slot.parameter(), sourceOf(slot)) : slot.value());
    }
    return values;
  }

  /** The stage instance for slot values {@code values} of {@link #slotValues}. */
  CompiledStage stageFor(List<Object> values) {
    return hasParameters ? instances.apply(new StageConstants(values)) : stage;
  }

  /**
   * The source of the parameter node that reads {@code slot}. A string parameter that a CASE of
   * string constants chooses has no node (the stage writes only its code), so its diagnostics name
   * the parameter by index.
   */
  private SourceRef sourceOf(StageIR.Slot slot) {
    for (StageIR.Node node : ir.nodes()) {
      if (node.op() == StageIR.Op.PARAMETER && ir.slots().get(node.slot()) == slot) {
        return node.source();
      }
    }
    String name = "$" + slot.parameter();
    return new SourceRef(0, name.length(), 1, 1, name);
  }

  /**
   * The region's worker state; with fused arguments it also hands the sink of the worker's pipeline
   * the fused update, active for every batch.
   */
  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    GeneratedRegionState state = new GeneratedRegionState(this, worker, input, true);
    if (fused != null) {
      FusedAggregateUpdate update = new FusedAggregateUpdate(fused);
      update.attach(state);
      worker.bindFusedUpdate(update);
    }
    return state;
  }

  /**
   * Whether {@code type} is a fixed-width value a generated stage loads and stores: an integer
   * width, the two-word {@code INT128}, {@code UINT128} and {@code INTERVAL}, {@code DOUBLE} or
   * {@code FLOAT}.
   */
  static boolean isFixedWidthValue(PhysicalTypeId type) {
    return type == PhysicalTypeId.INT128
        || type == PhysicalTypeId.UINT128
        || type == PhysicalTypeId.INTERVAL
        || type == PhysicalTypeId.DOUBLE
        || type == PhysicalTypeId.FLOAT
        || type == PhysicalTypeId.INT64
        || type == PhysicalTypeId.INT32
        || type == PhysicalTypeId.INT16
        || type == PhysicalTypeId.INT8
        || type == PhysicalTypeId.UINT64
        || type == PhysicalTypeId.UINT32
        || type == PhysicalTypeId.UINT16
        || type == PhysicalTypeId.UINT8;
  }

  /** The output layout of a projected node. */
  static io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout outputLayout(
      PhysicalTypeId type) {
    return switch (type) {
      case BOOL ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.booleanLayout(true);
      case INT32 ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(4, true);
      case INT64 ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(8, true);
      case UINT32 ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(4, true);
      case UINT64 ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(8, true);
      case INT16, UINT16 ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(2, true);
      case INT8, UINT8 ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(1, true);
      case DOUBLE ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(8, true);
      case FLOAT ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(4, true);
      case INT128, UINT128, INTERVAL ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(16, true);
      case ANY,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          STRING,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalStateException("no projection output layout for " + type);
    };
  }
}
