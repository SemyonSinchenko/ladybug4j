package io.github.semyonsinchenko.ladybug4j.binder.bound;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code NormalizedQueryPart}: the reading clauses of one query part, the projection that
 * closes it, and the optional predicate over that projection ({@code WITH ... WHERE}). The
 * supported subset binds one part, closed by {@code RETURN}, without a projection-body predicate.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record NormalizedQueryPart(
    List<BoundReadingClause> readingClauses,
    BoundProjectionBody projectionBody,
    Optional<BoundExpression> projectionBodyPredicate) {

  public NormalizedQueryPart {
    readingClauses = List.copyOf(readingClauses);
    Objects.requireNonNull(projectionBody, "projectionBody");
    Objects.requireNonNull(projectionBodyPredicate, "projectionBodyPredicate");
  }
}
