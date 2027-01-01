package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8ConstantPool;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The mutable state of binding one statement, owned by one {@link Binder#bind} call and never
 * shared: native {@code Binder}'s expression-ID counter and scope, the expression binder's order-by
 * mode, the binding-scoped constant pool, and the mutable pattern states of the bound nodes,
 * relationships and subquery graphs, keyed by unique name.
 */
final class BindingState {

  final Catalog catalog;
  final FunctionRegistry registry;
  final TableFunctionRegistry tableFunctions;
  final ConstantEvaluator constantEvaluator;
  final Utf8ConstantPool constants = new Utf8ConstantPool();
  final BinderScope scope = new BinderScope();

  /**
   * The parts of named path and recursive relationship values the statement reads; {@code null}
   * keeps every value whole.
   */
  PathValueUses pathValueUses;

  /** The path name of the pattern element being bound, or empty. */
  String currentPathName = "";

  /** The session time zone this statement binds under, by name and {@code TimeZones} handle. */
  String timeZoneId = "UTC";

  long timeZone = TimeZones.UTC;

  /** The instant of this binding in microseconds, read once, so a query sees one current time. */
  private long currentMicros = Long.MIN_VALUE;

  /**
   * The current instant; the first read marks the statement value-dependent, so each execution
   * binds again and no plan keeps an old time.
   */
  long currentMicros() {
    valueDependent = true;
    if (currentMicros == Long.MIN_VALUE) {
      Instant now = Instant.now();
      currentMicros = now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000;
    }
    return currentMicros;
  }

  final Map<String, NodeState> nodes = new LinkedHashMap<>();
  final Map<String, RelState> rels = new LinkedHashMap<>();

  /**
   * The {@code COUNT} arguments, by identity, that read a property of a node pattern variable in
   * scope where the {@code COUNT} is bound, the scope condition of native {@code
   * rewritePrimaryKeyToInternalID}: label pruning may still narrow the node to one table.
   */
  final Set<BoundExpression> countedNodeProperties =
      Collections.newSetFromMap(new IdentityHashMap<>());

  /**
   * The mutable query graph collection of every bound subquery, keyed by the subquery's unique
   * name, so the final snapshot sees pruning and label changes of the nodes it shares.
   */
  final Map<String, QueryGraphState.Collection> subqueryGraphs = new LinkedHashMap<>();

  /** Native {@code ExpressionBinderConfig::bindOrderByAfterAggregate}. */
  boolean bindOrderByAfterAggregate;

  /**
   * The position being bound where a subquery is excluded, such as {@code "an OPTIONAL MATCH
   * WHERE"}, or {@code null} where a subquery binds. Set by the clause binders around the
   * expressions they bind.
   */
  String subqueryExclusion;

  /** Native {@code ExpressionBinderConfig::bindingProjectionList}. */
  boolean bindingProjectionList;

  /**
   * The unique names of the node and relationship of the recursive pattern whose predicate is being
   * bound, else empty: a null test of either reads its internal ID, the only field a recursive step
   * always carries.
   */
  java.util.Set<String> recursiveStepVariables = java.util.Set.of();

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
      TableFunctionRegistry tableFunctions,
      ConstantEvaluator constantEvaluator,
      List<String> parameterNames,
      ParameterValues parameters) {
    this.catalog = catalog;
    this.registry = registry;
    this.tableFunctions = tableFunctions;
    this.constantEvaluator = constantEvaluator;
    this.parameterNames = List.copyOf(parameterNames);
    this.parameters = parameters;
  }

  /** Native {@code Binder::getUniqueExpressionName}: {@code "_" + id++ + "_" + name}. */
  String uniqueName(String name) {
    return "_" + lastExpressionId++ + "_" + name;
  }
}
