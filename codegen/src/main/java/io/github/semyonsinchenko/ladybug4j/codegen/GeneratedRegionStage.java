package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.string.StringEncodingFact;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStage;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.util.Arrays;
import java.util.List;

/**
 * A compiled region bound for execution: the stage IR and partition, the compiled stage bound to
 * the statement's constants, and the runtime policies. Each worker creates its own {@link
 * GeneratedRegionState} from it.
 *
 * <p>Lifetime: shared read-only by every worker of every execution of its prepared statement
 * ({@code IMMUTABLE_PLAN}).
 */
final class GeneratedRegionStage implements RegionStage {

  /** One string-template node: its input column, constant slot, and operation. */
  record StringNode(int node, int column, int slot, StringKernelPolicy.Operation operation) {}

  final StageIR ir;
  final Partition partition;
  final CompiledStage stage;
  final double denseThreshold;
  final StringKernelPolicy stringPolicy;
  final StringKernelPolicy.MachineFacts machine;
  final List<StringNode> strings;
  private final StringEncodingFact[] inputFacts;

  /** A stage whose inputs carry no declared encoding fact. */
  GeneratedRegionStage(
      StageIR ir,
      Partition partition,
      CompiledStage stage,
      double denseThreshold,
      StringKernelPolicy stringPolicy,
      StringKernelPolicy.MachineFacts machine) {
    this(ir, partition, stage, denseThreshold, stringPolicy, machine, unknownFacts(ir));
  }

  /**
   * A stage whose input column {@code i} has the producer-declared encoding fact {@code
   * inputFacts[i]}. No producer declares facts yet, so only tests pass anything but {@link
   * StringEncodingFact#UNKNOWN}; a declared ASCII input lets the policy choose the vector path.
   */
  GeneratedRegionStage(
      StageIR ir,
      Partition partition,
      CompiledStage stage,
      double denseThreshold,
      StringKernelPolicy stringPolicy,
      StringKernelPolicy.MachineFacts machine,
      StringEncodingFact[] inputFacts) {
    if (inputFacts.length != ir.columns().size()) {
      throw new IllegalArgumentException(
          inputFacts.length + " encoding facts for " + ir.columns().size() + " input columns");
    }
    this.ir = ir;
    this.partition = partition;
    this.stage = stage;
    this.denseThreshold = denseThreshold;
    this.stringPolicy = stringPolicy;
    this.machine = machine;
    this.strings = stringNodes(ir);
    this.inputFacts = inputFacts.clone();
  }

  private static StringEncodingFact[] unknownFacts(StageIR ir) {
    StringEncodingFact[] facts = new StringEncodingFact[ir.columns().size()];
    Arrays.fill(facts, StringEncodingFact.UNKNOWN);
    return facts;
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return new GeneratedRegionState(this, worker, input, true);
  }

  /** The declared encoding fact of input column {@code column}. */
  StringEncodingFact inputFact(int column) {
    return inputFacts[column];
  }

  private static List<StringNode> stringNodes(StageIR ir) {
    return CodegenTemplates.stringTemplateNodes(ir).stream()
        .map(
            id -> {
              StageIR.Node node = ir.nodes().get(id);
              StageIR.Node left = ir.nodes().get(node.inputs().get(0));
              StageIR.Node right = ir.nodes().get(node.inputs().get(1));
              StageIR.Node column = left.op() == StageIR.Op.LITERAL ? right : left;
              StageIR.Node literal = left.op() == StageIR.Op.LITERAL ? left : right;
              StringKernelPolicy.Operation operation =
                  node.kernel().implementation() == ScalarImplementation.CONTAINS
                      ? StringKernelPolicy.Operation.CONTAINS
                      : StringKernelPolicy.Operation.EQUALS;
              return new StringNode(id, column.column(), literal.slot(), operation);
            })
        .toList();
  }

  /** The output layout of a projected node. */
  static io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout outputLayout(
      PhysicalTypeId type) {
    return switch (type) {
      case BOOL ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.booleanLayout(true);
      case INT32 ->
          io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(4, true);
      case ANY,
          INT64,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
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
