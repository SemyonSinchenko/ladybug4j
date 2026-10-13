package io.github.semyonsinchenko.ladybug4j.main;

/**
 * A prepared statement bound to one {@link Connection}.
 *
 * <p>Native counterpart: {@code src/include/main/prepared_statement.h}. Preparation arrives with
 * the binder and query stages; until then the contract is a placeholder.
 *
 * <p>Lifetime: the prepared statement's bound plan is immutable after preparation ({@code
 * IMMUTABLE_PLAN}).
 */
public interface PreparedStatement extends AutoCloseable {}
