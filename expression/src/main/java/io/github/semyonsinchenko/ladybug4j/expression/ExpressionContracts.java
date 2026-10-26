package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code expression} contract catalog: exactly one support entry for every public contract type
 * of this module.
 */
public final class ExpressionContracts {

  /** Scalar vector evaluator: the semantic oracle and complete fallback. */
  public static final SupportEntry EXPRESSION_EVALUATOR =
      implemented(
          "expression",
          "ExpressionEvaluator",
          "LBJ-expression-evaluator",
          Set.of(StateOwnership.WORKER_LOCAL),
          "literal, reference, and function evaluators for the stage-12 implemented overloads (the"
              + " six comparisons over BOOL, INT64, DATE, STRING, and INTERNAL_ID, three-valued"
              + " AND, IS NOT NULL, CONTAINS, and string-to-date conversion) over all, indexed, and"
              + " bitmask selections with v0.21.1 results, nulls, filter selections, and first "
              + "errors");

  /** Builds worker-local evaluator trees from shared descriptions. */
  public static final SupportEntry EXPRESSION_EVALUATORS =
      implemented(
          "expression",
          "ExpressionEvaluators",
          "LBJ-expression-evaluators",
          Set.of(StateOwnership.WORKER_LOCAL),
          "native result-state resolution from children, placeholder rejection before "
              + "allocation, and cleanup of partially created trees");

  /** Immutable binder-free expression descriptions. */
  public static final SupportEntry EXPRESSION_DESCRIPTION =
      implemented(
          "expression",
          "ExpressionDescription",
          "LBJ-expression-description",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "literal, reference, function, and placeholder-family descriptions with structural "
              + "equality and cached hash codes");

  /** Input vector position. */
  public static final SupportEntry DATA_POS =
      implemented(
          "expression",
          "DataPos",
          "LBJ-expression-data-pos",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "native DataPos: chunk position and vector slot");

  /** Source span and rendering captured at mapping. */
  public static final SupportEntry SOURCE_REF =
      implemented(
          "expression",
          "SourceRef",
          "LBJ-expression-source-ref",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "parser code-point span and native expression rendering");

  /** Native evaluator family vocabulary. */
  public static final SupportEntry EVALUATOR_FAMILY =
      implemented(
          "expression",
          "EvaluatorFamily",
          "LBJ-expression-evaluator-family",
          Set.of(),
          "native v0.21.1 EvaluatorType codes 0-6 and 8");

  /** First evaluation error of a batch. */
  public static final SupportEntry EXPRESSION_EVALUATION_EXCEPTION =
      implemented(
          "expression",
          "ExpressionEvaluationException",
          "LBJ-expression-evaluation-exception",
          Set.of(),
          "unchanged v0.21.1 conversion message with the failing expression's span, rendering, "
              + "and row position");

  /** CASE ... ELSE evaluators. */
  public static final SupportEntry CASE_ELSE_EVALUATOR =
      placeholder(
          "expression",
          "CaseExpressionEvaluator",
          "LBJ-expression-case-else",
          Set.of(StateOwnership.WORKER_LOCAL));

  /** Path evaluators. */
  public static final SupportEntry PATH_EVALUATOR =
      placeholder(
          "expression",
          "PathExpressionEvaluator",
          "LBJ-expression-path",
          Set.of(StateOwnership.WORKER_LOCAL));

  /** Node and relationship pattern evaluators. */
  public static final SupportEntry NODE_REL_EVALUATOR =
      placeholder(
          "expression",
          "PatternExpressionEvaluator",
          "LBJ-expression-node-rel",
          Set.of(StateOwnership.WORKER_LOCAL));

  /** Lambda parameter evaluators. */
  public static final SupportEntry LAMBDA_PARAM_EVALUATOR =
      placeholder(
          "expression",
          "LambdaParamEvaluator",
          "LBJ-expression-lambda-param",
          Set.of(StateOwnership.WORKER_LOCAL));

  /** List lambda evaluators. */
  public static final SupportEntry LIST_LAMBDA_EVALUATOR =
      placeholder(
          "expression",
          "ListLambdaEvaluator",
          "LBJ-expression-list-lambda",
          Set.of(StateOwnership.WORKER_LOCAL));

  private ExpressionContracts() {}

  /** Every {@code expression} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        EXPRESSION_EVALUATOR,
        EXPRESSION_EVALUATORS,
        EXPRESSION_DESCRIPTION,
        DATA_POS,
        SOURCE_REF,
        EVALUATOR_FAMILY,
        EXPRESSION_EVALUATION_EXCEPTION,
        CASE_ELSE_EVALUATOR,
        PATH_EVALUATOR,
        NODE_REL_EVALUATOR,
        LAMBDA_PARAM_EVALUATOR,
        LIST_LAMBDA_EVALUATOR);
  }
}
