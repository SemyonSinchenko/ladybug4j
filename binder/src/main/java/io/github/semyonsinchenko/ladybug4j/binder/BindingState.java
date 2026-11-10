package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The mutable state of binding one statement, owned by one {@link Binder#bind} call and never
 * shared: native {@code Binder}'s expression-ID counter and scope, the expression binder's order-by
 * mode, the binding-scoped constant pool, and the mutable pattern states of the bound nodes,
 * relationships and subquery graphs, keyed by unique name.
 */
final class BindingState {

  final Catalog catalog;
  final FunctionRegistry registry;
  final ConstantEvaluator constantEvaluator;
  final Utf8ConstantPool constants = new Utf8ConstantPool();
  final BinderScope scope = new BinderScope();
  final Map<String, NodeState> nodes = new LinkedHashMap<>();
  final Map<String, RelState> rels = new LinkedHashMap<>();

  /**
   * The mutable query graph collection of every bound subquery, keyed by the subquery's unique
   * name, so the final snapshot sees pruning and label changes of the nodes it shares.
   */
  final Map<String, QueryGraphState.Collection> subqueryGraphs = new LinkedHashMap<>();

  /** Native {@code ExpressionBinderConfig::bindOrderByAfterAggregate}. */
  boolean bindOrderByAfterAggregate;

  /**
   * The position being bound where a subquery is excluded (design P4 of change 117), such as {@code
   * "an OPTIONAL MATCH WHERE"}, or {@code null} where a subquery binds. Set by the clause binders
   * around the expressions they bind.
   */
  String subqueryExclusion;

  /** Native {@code ExpressionBinderConfig::bindingProjectionList}. */
  boolean bindingProjectionList;

  /**
   * Native {@code ExpressionBinderConfig::projectionAggregateNames}: the fresh unique name given to
   * each structural aggregate name that collides with the scope, per projection list.
   */
  Map<String, String> projectionAggregateNames = new HashMap<>();

  /** The statement's parameter names in source order; a parameter's index is its position. */
  final List<String> parameterNames;

  /** The supplied parameter values; only {@code SKIP}/{@code LIMIT} read a value. */
  final ParameterValues parameters;

  /**
   * The current type of each untyped-null parameter a static cast retyped. Native's occurrences of
   * one parameter share one value object, and {@code ParameterExpression::cast} retypes it, so a
   * later occurrence binds with the new type.
   */
  final Map<String, LogicalType> retypedParameters = new HashMap<>();

  /** Whether binding read a parameter value ({@link BoundStatement#valueDependent()}). */
  boolean valueDependent;

  private int lastExpressionId;

  BindingState(
      Catalog catalog,
      FunctionRegistry registry,
      ConstantEvaluator constantEvaluator,
      List<String> parameterNames,
      ParameterValues parameters) {
    this.catalog = catalog;
    this.registry = registry;
    this.constantEvaluator = constantEvaluator;
    this.parameterNames = List.copyOf(parameterNames);
    this.parameters = parameters;
  }

  /** Native {@code Binder::getUniqueExpressionName}: {@code "_" + id++ + "_" + name}. */
  String uniqueName(String name) {
    return "_" + lastExpressionId++ + "_" + name;
  }
}
