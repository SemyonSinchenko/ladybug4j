package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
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

  /**
   * Binds {@code statement} against {@code snapshot} and {@code registry}, folding constants that
   * involve list values through {@code constants}.
   */
  public static BoundStatement bind(
      Statement statement,
      CatalogSnapshot snapshot,
      FunctionRegistry registry,
      ConstantEvaluator constants) {
    Objects.requireNonNull(statement, "statement");
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(registry, "registry");
    Objects.requireNonNull(constants, "constants");
    if (!(statement instanceof RegularQuery query)) {
      throw new IllegalArgumentException(
          "only QUERY statements bind: " + statement.statementType());
    }
    BindingState state = new BindingState(snapshot.catalog(), registry, constants);
    try {
      return new QueryBinder(state).bind(query, snapshot);
    } finally {
      // Bound literals keep their immutable constants; the interning map is binding-local.
      state.constants.close();
    }
  }
}
