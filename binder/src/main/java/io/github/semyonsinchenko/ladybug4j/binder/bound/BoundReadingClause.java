package io.github.semyonsinchenko.ladybug4j.binder.bound;

/**
 * Native {@code BoundReadingClause}: the closed set of bound reading clauses. Every consumer
 * dispatches with an exhaustive switch, so a new clause kind fails compilation wherever it is not
 * yet handled.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public sealed interface BoundReadingClause
    permits BoundMatchClause, BoundUnwindClause, BoundCallClause {}
