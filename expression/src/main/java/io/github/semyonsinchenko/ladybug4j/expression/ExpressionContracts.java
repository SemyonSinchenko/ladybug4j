package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;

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
          "literal, reference, function, CASE, lambda parameter, and list lambda evaluators for"
              + " the implemented overloads (the six comparisons over BOOL, every integer width,"
              + " DATE, STRING, INTERNAL_ID, and query-admitted LIST, ARRAY, STRUCT, MAP and UNION"
              + " values, three-valued AND, OR and NOT with short-circuit (a right operand that"
              + " may raise runs only on the rows the left leaves undecided, a recorded divergence"
              + " from native, which evaluates both), IS NULL, IS NOT NULL, CONTAINS, checked +,"
              + " -, *, /, % and negation and the casts of every integer width, INT128, UINT128"
              + " and DECIMAL(p, s) comparisons, arithmetic and casts, INTERVAL comparisons by the"
              + " normalized rule and its field-wise, date and timestamp operators with checked"
              + " errors, string-to-date conversion, the"
              + " list functions, and the struct, map and union functions,"
              + " where map keys and values keep fixed-width nulls, extracting an inactive"
              + " union member is null, and a null map key never matches MAP_EXTRACT, three"
              + " recorded divergences from native's lost information) over all, indexed, and"
              + " bitmask selections with v0.22.1 results, nulls, filter selections, and error"
              + " messages");

  /** Builds worker-local evaluator trees from shared descriptions. */
  public static final SupportEntry EXPRESSION_EVALUATORS =
      implemented(
          "expression",
          "ExpressionEvaluators",
          "LBJ-expression-evaluators",
          Set.of(StateOwnership.WORKER_LOCAL),
          "native result-state resolution from children and cleanup of partially created"
              + " trees");

  /** Immutable binder-free expression descriptions. */
  public static final SupportEntry EXPRESSION_DESCRIPTION =
      implemented(
          "expression",
          "ExpressionDescription",
          "LBJ-expression-description",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "literal, query parameter, reference, function, CASE, lambda variable, and list lambda"
              + " descriptions with complete logical types, structural equality, and cached hash"
              + " codes");

  /** Query parameter values of one execution. */
  public static final SupportEntry EXECUTION_PARAMETERS =
      implemented(
          "expression",
          "ExecutionParameters",
          "LBJ-expression-execution-parameters",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one execution's parameter values by index as literal constants (BOOL, every integer"
              + " width, INT128 and decimals as two words, DOUBLE, FLOAT, DATE days, UTF-8 STRING,"
              + " null), resolved once per evaluator into a flat literal");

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
          "native v0.22.1 EvaluatorType codes 0-6 and 8");

  /** First evaluation error of a batch. */
  public static final SupportEntry EXPRESSION_EVALUATION_EXCEPTION =
      implemented(
          "expression",
          "ExpressionEvaluationException",
          "LBJ-expression-evaluation-exception",
          Set.of(),
          "the evaluation error's category and message, with the failing expression's span,"
              + " rendering, and row position");

  /** CASE ... ELSE evaluators. */
  public static final SupportEntry CASE_EVALUATOR =
      implemented(
          "expression",
          "CaseExpressionEvaluator",
          "LBJ-expression-case",
          Set.of(StateOwnership.WORKER_LOCAL),
          "simple and searched CASE: each WHEN over the selected rows no earlier WHEN matched, each"
              + " THEN over its matches and the ELSE over the rest, a null WHEN being no match, so"
              + " a branch never fails on rows it does not produce (a recorded divergence from"
              + " native, which evaluates every branch over the whole batch); every query-admitted"
              + " result type is copied from its branch in row order, and the branch table,"
              + " selections and result vector are reused across batches");

  /** Path evaluators. */
  public static final SupportEntry PATH_EVALUATOR =
      implemented(
          "expression",
          "PathExpressionEvaluator",
          "LBJ-expression-path",
          Set.of(StateOwnership.WORKER_LOCAL),
          "a named path over directed segments assembled from its node values, fixed relationship"
              + " values and recursive relationship values in pattern order through the one"
              + " PATH_PACK definition, fields matched by name with null for a field a segment"
              + " lacks, and only the first node for a path without relationships; the result"
              + " vector and both element domains are reused across batches");

  /** Node and relationship pattern evaluators. */
  public static final SupportEntry NODE_REL_EVALUATOR =
      implemented(
          "expression",
          "PatternExpressionEvaluator",
          "LBJ-expression-node-rel",
          Set.of(StateOwnership.WORKER_LOCAL),
          "a directed node or relationship value assembled from its _ID, _LABEL and property"
              + " children (and a relationship's stored _SRC/_DST node IDs) through the one"
              + " PATTERN_PACK definition, null exactly where _ID is null; flat children broadcast"
              + " as for functions, and the result vector is reused across batches");

  /** Lambda parameter evaluators. */
  public static final SupportEntry LAMBDA_PARAM_EVALUATOR =
      implemented(
          "expression",
          "LambdaParamEvaluator",
          "LBJ-expression-lambda-param",
          Set.of(StateOwnership.WORKER_LOCAL),
          "a list lambda's variable: the element vector its enclosing list lambda fills per child"
              + " batch");

  /** List lambda evaluators. */
  public static final SupportEntry LIST_LAMBDA_EVALUATOR =
      implemented(
          "expression",
          "ListLambdaEvaluator",
          "LBJ-expression-list-lambda",
          Set.of(StateOwnership.WORKER_LOCAL),
          "LIST_TRANSFORM, LIST_FILTER and the quantifiers ALL, ANY, NONE and SINGLE over bounded"
              + " child batches of selected parents' elements in native order, with per-element"
              + " captured parent values, nested lambdas, cancellation between child batches, and"
              + " the first body error by parent row; a quantifier counts valid true predicates"
              + " per parent; LIST_REDUCE (ListReduceEvaluator) folds bounded chunks of parents"
              + " one element position at a time and fails on an empty list; a quantifier"
              + " predicate that does not use its variable is evaluated per element like any"
              + " other");

  private ExpressionContracts() {}

  /** Every {@code expression} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        EXPRESSION_EVALUATOR,
        EXPRESSION_EVALUATORS,
        EXPRESSION_DESCRIPTION,
        EXECUTION_PARAMETERS,
        DATA_POS,
        SOURCE_REF,
        EVALUATOR_FAMILY,
        EXPRESSION_EVALUATION_EXCEPTION,
        CASE_EVALUATOR,
        PATH_EVALUATOR,
        NODE_REL_EVALUATOR,
        LAMBDA_PARAM_EVALUATOR,
        LIST_LAMBDA_EVALUATOR);
  }
}
