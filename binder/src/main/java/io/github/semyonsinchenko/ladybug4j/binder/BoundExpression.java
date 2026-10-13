package io.github.semyonsinchenko.ladybug4j.binder;

/**
 * Root contract of every bound expression.
 *
 * <p>Native counterpart: {@code src/include/binder/expression} expression hierarchy. Expression
 * typing and binding arrive with a later stage; until then this is a name-level contract only.
 *
 * <p>Lifetime: a bound expression is immutable plan state fixed after binding ({@code
 * IMMUTABLE_PLAN}).
 */
public interface BoundExpression {}
