package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import java.util.Objects;

/**
 * One conjunct pushed onto a scan or extension as a zone-map hint for {@code property}, as native
 * {@code setPropertyPredicates} records it. It never replaces a filter: validation requires a
 * filter that applies the same conjunct. The bound conjunct is kept; conversion to a storage column
 * predicate belongs to the storage scan.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record PushedPredicate(PropertyExpression property, BoundExpression conjunct) {

  public PushedPredicate {
    Objects.requireNonNull(property, "property");
    Objects.requireNonNull(conjunct, "conjunct");
  }
}
