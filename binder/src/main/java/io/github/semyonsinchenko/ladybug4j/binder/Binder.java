package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionKind;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedParameterExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import java.util.Objects;

/**
 * The binder entry point: turns one parsed {@code QUERY} statement into an immutable, fully typed,
 * catalog-resolved {@link BoundStatement} with Ladybug {@code v0.22.1} scoping, unique names,
 * function resolution, and error text.
 *
 * <p>Binding reads the catalog snapshot and function registry and never mutates them or the parsed
 * statement; it performs no storage access, and native memory is allocated only by the caller's
 * {@link ConstantEvaluator} while it folds a list constant. Each call owns its expression-ID
 * counter, scope, and constant pool, so concurrent binds share nothing mutable and repeated binds
 * produce equal results.
 *
 * <p>Failures: {@link BinderException} carries the exact native message and the span of the
 * offending construct; {@link io.github.semyonsinchenko.ladybug4j.common.support.
 * UnsupportedFeatureException} names a stable feature for natively valid queries outside the
 * supported subset. No partial statement is observable after a failure.
 */
public final class Binder {

  private Binder() {}

  /** Binds {@code statement} without parameter values. */
  public static BoundStatement bind(
      Statement statement,
      CatalogSnapshot snapshot,
      FunctionRegistry registry,
      ConstantEvaluator constants) {
    return bind(statement, snapshot, registry, constants, ParameterValues.empty());
  }

  /**
   * Binds {@code statement} against {@code snapshot} and {@code registry} with the query parameter
   * values {@code parameters}, folding constants that involve list values through {@code
   * constants}.
   *
   * <p>Before anything binds, the first parameter name in source order without a value fails with
   * native's {@code Parameter <name> not found.}, which native raises before rebinding. Values no
   * parameter uses are ignored. The bound statement depends on the parameter types only, except for
   * a parameter {@code SKIP}/{@code LIMIT}, whose value binds and marks the statement {@link
   * BoundStatement#valueDependent()}.
   */
  public static BoundStatement bind(
      Statement statement,
      CatalogSnapshot snapshot,
      FunctionRegistry registry,
      ConstantEvaluator constants,
      ParameterValues parameters) {
    return bind(statement, snapshot, registry, constants, parameters, "UTC");
  }

  /**
   * Binds {@code statement} as {@link #bind(Statement, CatalogSnapshot, FunctionRegistry,
   * ConstantEvaluator, ParameterValues)} under the session time zone {@code timeZone}, a valid zone
   * name, which zone-dependent casts and functions fix into the bound statement.
   */
  public static BoundStatement bind(
      Statement statement,
      CatalogSnapshot snapshot,
      FunctionRegistry registry,
      ConstantEvaluator constants,
      ParameterValues parameters,
      String timeZone) {
    return bind(
        statement,
        snapshot,
        registry,
        TableFunctionRegistry.builtIn(),
        constants,
        parameters,
        timeZone);
  }

  /**
   * Binds {@code statement} as {@link #bind(Statement, CatalogSnapshot, FunctionRegistry,
   * ConstantEvaluator, ParameterValues, String)}, with {@code CALL} resolving the table functions
   * of {@code tableFunctions}.
   */
  public static BoundStatement bind(
      Statement statement,
      CatalogSnapshot snapshot,
      FunctionRegistry registry,
      TableFunctionRegistry tableFunctions,
      ConstantEvaluator constants,
      ParameterValues parameters,
      String timeZone) {
    Objects.requireNonNull(statement, "statement");
    Objects.requireNonNull(tableFunctions, "tableFunctions");
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(registry, "registry");
    Objects.requireNonNull(constants, "constants");
    Objects.requireNonNull(parameters, "parameters");
    if (!(statement instanceof RegularQuery query)) {
      throw new IllegalArgumentException(
          "only QUERY statements bind: " + statement.statementType());
    }
    requireParameterValues(query, parameters);
    BindingState state =
        new BindingState(
            snapshot.catalog(),
            registry,
            tableFunctions,
            constants,
            query.parameterNames(),
            parameters);
    state.timeZoneId = timeZone;
    state.timeZone = TimeZones.resolve(timeZone);
    state.pathValueUses =
        PathValueUses.of(
            query,
            name ->
                registry.nativeEntryKind(name).map("AGGREGATE_FUNCTION_ENTRY"::equals).orElse(false)
                    || registry
                        .lookup(name)
                        .map(descriptor -> descriptor.kind() == FunctionKind.AGGREGATE)
                        .orElse(false));
    try {
      return new QueryBinder(state).bind(query, snapshot);
    } finally {
      // Bound literals keep their immutable constants; the interning map is binding-local.
      state.constants.close();
    }
  }

  /**
   * Fails with native's message for the first parameter of {@code query} in source order that has
   * no value in {@code parameters}. Native iterates an unordered set, so the reported name of
   * several missing ones is unspecified there.
   */
  public static void requireParameterValues(RegularQuery query, ParameterValues parameters) {
    for (ParsedParameterExpression parameter : query.parameters()) {
      if (!parameters.contains(parameter.name())) {
        throw new BinderException(
            "Parameter " + parameter.name() + " not found.", parameter.span());
      }
    }
  }
}
