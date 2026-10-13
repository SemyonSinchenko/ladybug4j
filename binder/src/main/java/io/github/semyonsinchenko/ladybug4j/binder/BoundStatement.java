package io.github.semyonsinchenko.ladybug4j.binder;

/**
 * Root contract of every bound statement.
 *
 * <p>Native counterpart: {@code src/include/binder/statement} statement hierarchy. Binding itself
 * arrives with a later stage; until then the binder provides only this root and deterministic
 * placeholder rejection.
 *
 * <p>Lifetime: a bound statement is immutable plan state fixed after binding ({@code
 * IMMUTABLE_PLAN}).
 */
public interface BoundStatement {}
