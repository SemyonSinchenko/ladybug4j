package io.github.semyonsinchenko.ladybug4j.binder.spi;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import java.util.List;

/**
 * One {@code CALL} of a {@link TableFunction} while a statement binds.
 *
 * <p>Lifetime: valid only during {@link TableFunction#call}.
 */
public interface TableFunctionCall {

  /** The function name as the query wrote it. */
  String typedName();

  /** The bound argument expressions, in order. */
  List<BoundExpression> arguments();

  /**
   * The constant value of argument {@code index}.
   *
   * @throws RuntimeException the binder's error when the argument is a parameter or not a literal
   */
  BoundValue constant(int index);

  /** The catalog snapshot the statement binds against. */
  Catalog catalog();

  /** A {@code STRING} value of {@code text} for a result row. */
  BoundValue text(String text);
}
