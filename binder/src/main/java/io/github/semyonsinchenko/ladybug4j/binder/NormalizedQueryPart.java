package io.github.semyonsinchenko.ladybug4j.binder;

import java.util.List;
import java.util.Objects;

/**
 * Native {@code NormalizedQueryPart}: the reading clauses of one query part and the projection that
 * closes it. The supported subset binds exactly one part, closed by {@code RETURN}.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record NormalizedQueryPart(
    List<BoundMatchClause> readingClauses, BoundProjectionBody projectionBody) {

  public NormalizedQueryPart {
    readingClauses = List.copyOf(readingClauses);
    Objects.requireNonNull(projectionBody, "projectionBody");
  }
}
