package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.util.Arrays;

/**
 * Runs one generated fused stage (variants 2, 3, 4) per batch: fills the reused {@link StageArgs}
 * from the batch, calls the stage once, and raises the first error under the error-order protocol.
 */
final class FusedEvaluator implements Evaluator {
  private final StagePlan plan;
  private final FusedStage stage;
  private final StageArgs args;

  FusedEvaluator(StagePlan plan, FusedStage stage) {
    this.plan = plan;
    this.stage = stage;
    this.args = new StageArgs(plan.columnCount, plan.constants.clone(), plan.nodeCount());
  }

  /** The generated class's name ({@code Class.getName}), to find its JIT compilations. */
  String stageClassName() {
    return stage.getClass().getName();
  }

  @Override
  public int run(Batch batch, Output output) {
    boolean noNulls = true;
    for (int column : plan.columns) {
      Column source = batch.columns[column];
      args.data[column] = source.data;
      args.validity[column] = source.validity;
      args.rowOffset[column] = source.offset;
      noNulls &= source.noNulls;
    }
    args.noNulls = noNulls;
    args.rowCount = batch.rowCount;
    Selection selection = batch.selection;
    args.selKind = selection.kind;
    args.selCount = selection.count;
    args.selPositions = selection.positions;
    args.selWords = selection.words;
    args.outPositions = output.positions;
    Column out = output.column;
    if (out != null) {
      args.outData = out.data;
      args.outValidity = out.validity;
      args.outOffset = out.offset;
      out.noNulls = noNulls;
    }
    args.csrOffsets = batch.csrOffsets;
    args.hashKeys = batch.hashKeys;
    args.hashRows = batch.hashRows;
    args.hashMask = batch.hashMask;
    int[] errors = args.errorRow;
    Arrays.fill(errors, -1);
    int count = stage.run(args);
    for (int node = 0; node < errors.length; node++) {
      if (errors[node] >= 0) {
        throw new EvaluationException(node, errors[node]);
      }
    }
    return count;
  }
}
