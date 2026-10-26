package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code processor} contract catalog: exactly one support entry for every public contract type
 * of this module.
 */
public final class ProcessorContracts {

  /** Groups chunks, multiplicities, and factorization domains for one operator pipeline. */
  public static final SupportEntry RESULT_SET =
      implemented(
          "processor",
          "ResultSet",
          "LBJ-processor-result-set",
          Set.of(StateOwnership.WORKER_LOCAL, StateOwnership.BATCH_LOCAL),
          "closeable grouping of ordered DataChunks with positive checked multiplicity");

  /** Bounded per-worker/per-pipeline pool of reusable result-set slots. */
  public static final SupportEntry RESULT_SET_POOL =
      implemented(
          "processor",
          "ResultSetPool",
          "LBJ-processor-result-set-pool",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "bounded result-slot reuse on the common chunk-pool slot protocol: shell-paired "
              + "generations, alternating result-state shapes, published-slot discard, and leak "
              + "diagnostics at close");

  /** Worker- and batch-local borrow handle of one pooled result generation. */
  public static final SupportEntry POOLED_RESULT =
      implemented(
          "processor",
          "PooledResult",
          "LBJ-processor-pooled-result",
          Set.of(StateOwnership.WORKER_LOCAL, StateOwnership.BATCH_LOCAL),
          "generation-guarded borrow handle over one pooled result slot; markPublished discards "
              + "both slots at close and a double return is rejected");

  /** Root contract of every physical operator. */
  public static final SupportEntry PHYSICAL_OPERATOR =
      placeholder(
          "processor",
          "PhysicalOperator",
          "LBJ-processor-physical-operator",
          Set.of(
              StateOwnership.IMMUTABLE_PLAN,
              StateOwnership.EXECUTION_GLOBAL,
              StateOwnership.WORKER_LOCAL));

  /** Physical plan produced by the mapper after optimization. */
  public static final SupportEntry PHYSICAL_PLAN =
      placeholder(
          "processor",
          "PhysicalPlan",
          "LBJ-processor-physical-plan",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Maps optimized logical plans to physical plans and pipelines. */
  public static final SupportEntry PHYSICAL_MAPPER =
      placeholder(
          "processor",
          "PhysicalMapper",
          "LBJ-processor-physical-mapper",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Maps bound expressions to binder-free evaluator descriptions. */
  public static final SupportEntry EXPRESSION_MAPPER =
      implemented(
          "processor",
          "ExpressionMapper",
          "LBJ-processor-expression-mapper",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "input-first resolution by unique name, literals, and scalar functions with a kernel "
              + "descriptor; stable diagnostics for unresolvable expressions, aggregates, and "
              + "overloads without a scalar kernel");

  /** One pipeline of the decomposed physical plan. */
  public static final SupportEntry PIPELINE =
      placeholder(
          "processor",
          "Pipeline",
          "LBJ-processor-pipeline",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.EXECUTION_GLOBAL));

  /** One unit of pipeline execution run by a worker. */
  public static final SupportEntry TASK =
      placeholder("processor", "Task", "LBJ-processor-task", Set.of(StateOwnership.WORKER_LOCAL));

  /** Worker-local operator state. */
  public static final SupportEntry OPERATOR_LOCAL_STATE =
      placeholder(
          "processor",
          "OperatorLocalState",
          "LBJ-processor-operator-local-state",
          Set.of(StateOwnership.WORKER_LOCAL));

  /** Execution-shared operator state. */
  public static final SupportEntry OPERATOR_SHARED_STATE =
      placeholder(
          "processor",
          "OperatorSharedState",
          "LBJ-processor-operator-shared-state",
          Set.of(StateOwnership.EXECUTION_GLOBAL));

  /** The named physical-operator vocabulary with explicit stable codes. */
  public static final SupportEntry PHYSICAL_OPERATOR_KIND =
      implemented(
          "processor",
          "PhysicalOperatorKind",
          "LBJ-processor-physical-operator-kind",
          Set.of(),
          "explicit stable codes 10-60; the six named kinds stay visible physical operators, not "
              + "generated-stage operations");

  private ProcessorContracts() {}

  /** Every {@code processor} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        RESULT_SET,
        RESULT_SET_POOL,
        POOLED_RESULT,
        PHYSICAL_OPERATOR,
        PHYSICAL_PLAN,
        PHYSICAL_MAPPER,
        EXPRESSION_MAPPER,
        PIPELINE,
        TASK,
        OPERATOR_LOCAL_STATE,
        OPERATOR_SHARED_STATE,
        PHYSICAL_OPERATOR_KIND);
  }
}
