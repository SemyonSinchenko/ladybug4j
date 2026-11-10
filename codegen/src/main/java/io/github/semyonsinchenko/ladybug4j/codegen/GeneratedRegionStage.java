package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.RegionStage;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import java.util.ArrayList;
import java.util.List;

/**
 * A compiled region bound for execution: the stage IR and partition, the compiled stage bound to
 * the statement's constants, and the fallible nodes the deferred first-error protocol indexes. Each
 * worker creates its own {@link GeneratedRegionState} from it.
 *
 * <p>Lifetime: shared read-only by every worker of every execution of its prepared statement
 * ({@code IMMUTABLE_PLAN}).
 */
final class GeneratedRegionStage implements RegionStage {

  final StageIR ir;
  final Partition partition;
  final CompiledStage stage;

  /** The fallible node IDs in scalar evaluation order; index {@code k} is fail slot {@code k}. */
  final int[] fallibleNodes;

  GeneratedRegionStage(StageIR ir, Partition partition, CompiledStage stage) {
    this.ir = ir;
    this.partition = partition;
    this.stage = stage;
    List<Integer> fallible = new ArrayList<>();
    for (StageIR.Node node : ir.nodes()) {
      if (node.fallible()) {
        fallible.add(node.id());
      }
    }
    this.fallibleNodes = fallible.stream().mapToInt(Integer::intValue).toArray();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    return new GeneratedRegionState(this, worker, input, true);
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
      case ANY,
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
