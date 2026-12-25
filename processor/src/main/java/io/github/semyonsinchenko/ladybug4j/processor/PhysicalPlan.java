package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.join.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A mapped physical plan: the operator tree rooted at a result collector and its pipelines in
 * dependency order (every pipeline after the pipelines it depends on; the root pipeline last).
 *
 * <p>Native counterpart: {@code PhysicalPlan} of {@code src/include/processor/physical_plan.h}. The
 * plan is immutable and holds no execution state, so it can be executed more than once, each time
 * with a fresh {@link ExecutionContext}.
 *
 * <p>The plan also records, per operator, the semi maskers targeting it, derived from each masker's
 * resolved targets; mask targets read it when their pipeline starts. And it records, per operator,
 * the last pipeline that reads its shared state: its own pipeline, the pipelines of operators that
 * declare reading it ({@link PhysicalOperator#sharedStateReads()}), and the pipelines of the
 * targets of a semi masker.
 *
 * <p>Lifetime: fixed once mapped ({@code IMMUTABLE_PLAN}).
 */
public final class PhysicalPlan {

  private final PhysicalOperator root;
  private final List<Pipeline> pipelines;
  private final PhysicalOperator[] operatorsById;
  private final List<String> columnNames;
  private final int[][] maskersByTarget;
  private final int[] sharedStateEnds;

  PhysicalPlan(
      PhysicalOperator root,
      List<Pipeline> pipelines,
      List<PhysicalOperator> operatorsById,
      List<String> columnNames) {
    if (pipelines.isEmpty())
      throw new IllegalArgumentException("physical plan requires at least one pipeline");
    for (PhysicalOperator operator : pipelines.getLast().operators()) {
      if (operator instanceof IterativeSink)
        throw new IllegalStateException(
            "iterative operator " + operator.id() + " cannot be in the root pipeline");
    }
    this.root = root;
    this.pipelines = List.copyOf(pipelines);
    this.operatorsById = operatorsById.toArray(PhysicalOperator[]::new);
    this.columnNames = List.copyOf(columnNames);
    List<List<Integer>> maskers = new ArrayList<>();
    for (int id = 0; id < this.operatorsById.length; id++) {
      maskers.add(new ArrayList<>());
    }
    for (PhysicalOperator operator : this.operatorsById) {
      if (operator instanceof SemiMasker masker) {
        for (int target : masker.targetIds()) {
          maskers.get(target).add(masker.id());
        }
      }
    }
    this.maskersByTarget = new int[operatorsById.size()][];
    for (int id = 0; id < maskersByTarget.length; id++) {
      maskersByTarget[id] = maskers.get(id).stream().mapToInt(Integer::intValue).toArray();
    }
    this.sharedStateEnds = new int[this.operatorsById.length];
    java.util.Arrays.fill(sharedStateEnds, -1);
    for (int p = 0; p < this.pipelines.size(); p++) {
      for (PhysicalOperator operator : this.pipelines.get(p).operators()) {
        sharedStateEnds[operator.id()] = Math.max(sharedStateEnds[operator.id()], p);
        for (int read : operator.sharedStateReads()) {
          sharedStateEnds[read] = Math.max(sharedStateEnds[read], p);
        }
        for (int masker : maskersByTarget[operator.id()]) {
          sharedStateEnds[masker] = Math.max(sharedStateEnds[masker], p);
        }
      }
    }
  }

  /**
   * The position in {@link #pipelines()} of the last pipeline that reads operator {@code id}'s
   * shared state; -1 for an operator in no pipeline.
   */
  int sharedStateEnd(int id) {
    return sharedStateEnds[id];
  }

  /** The root result collector. */
  public PhysicalOperator root() {
    return root;
  }

  /** The pipelines in dependency order; {@code pipelines().getLast()} ends at the root. */
  public List<Pipeline> pipelines() {
    return pipelines;
  }

  /** The number of operators; IDs are {@code [0, operatorCount())}. */
  public int operatorCount() {
    return operatorsById.length;
  }

  /** The operator with mapper ID {@code id}. */
  public PhysicalOperator operator(int id) {
    return operatorsById[id];
  }

  /** The semi maskers whose masks operator {@code id} reads, in ID order; empty for most. */
  int[] maskersOf(int id) {
    return maskersByTarget[id];
  }

  /** The result column types, in output order: the root collector's types. */
  public List<LogicalTypeId> columnTypes() {
    return ((ResultCollector) root).types();
  }

  /** The complete result column types, in output order. */
  public List<LogicalType> columnLogicalTypes() {
    return ((ResultCollector) root).logicalTypes();
  }

  /** The result column names, in output order. */
  public List<String> columnNames() {
    return columnNames;
  }

  /**
   * The physical explanation: every pipeline with its dependencies, its operators from sink to
   * source with IDs and configuration, and its generated-block regions. Deterministic for one
   * logical plan.
   */
  public String explain() {
    List<String> lines = new ArrayList<>();
    lines.add(
        "PHYSICAL PLAN: "
            + operatorsById.length
            + " operators, "
            + pipelines.size()
            + " pipelines, columns="
            + columnNames);
    for (Pipeline pipeline : pipelines) {
      List<Integer> dependencies = new ArrayList<>();
      for (Pipeline dependency : pipeline.dependencies()) {
        dependencies.add(dependency.id());
      }
      lines.add(
          "PIPELINE "
              + pipeline.id()
              + " source=#"
              + pipeline.source().id()
              + " sink=#"
              + pipeline.sink().id()
              + " dependsOn="
              + dependencies
              + (pipeline.boundNodeBatches() ? " capacity=" + Pipeline.BOUND_NODE_CAPACITY : ""));
      List<PhysicalOperator> operators = pipeline.operators();
      for (int i = operators.size() - 1; i >= 0; i--) {
        PhysicalOperator operator = operators.get(i);
        String masked =
            maskersByTarget[operator.id()].length == 0
                ? ""
                : " maskedBy=" + Arrays.toString(maskersByTarget[operator.id()]);
        String description = operator.describe();
        lines.add(
            "  #"
                + operator.id()
                + " "
                + operator.type().name()
                + (description.isEmpty() ? "" : " " + description)
                + masked);
      }
      for (int c = 0; c < pipeline.descriptor().chunks().size(); c++) {
        ResultSetDescriptor.ChunkDescriptor chunk = pipeline.descriptor().chunks().get(c);
        lines.add(
            "  chunk "
                + c
                + (chunk.singleState() ? " single-state" : chunk.flat() ? " flat" : " unflat")
                + (chunk.operatorOwned() ? " operator-owned" : "")
                + " "
                + chunk.expressions());
      }
      for (ExpressionStageRegion region : pipeline.expressionStages()) {
        lines.add(
            "  expression stage "
                + region.operatorIds()
                + " in="
                + positions(region.inputs())
                + " out="
                + positions(region.outputs()));
      }
    }
    return String.join("\n", lines) + "\n";
  }

  public static String positions(List<DataPos> positions) {
    List<String> rendered = new ArrayList<>(positions.size());
    for (DataPos position : positions) {
      rendered.add(position.chunkPosition() + ":" + position.vectorPosition());
    }
    return rendered.toString();
  }
}
