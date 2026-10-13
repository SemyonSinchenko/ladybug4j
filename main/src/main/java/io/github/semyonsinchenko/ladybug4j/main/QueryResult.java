package io.github.semyonsinchenko.ladybug4j.main;

/**
 * The result of one query execution.
 *
 * <p>Native counterpart: {@code src/include/main/query_result.h}. A client result owns
 * independently retained leases and remains valid after query-scope cleanup until {@link #close()};
 * leaked client results may be logged, but cleaners are never the normal release path. Execution
 * arrives with the pipeline runtime stages; until then the contract is a placeholder.
 *
 * <p>Lifetime: result state belongs to one client execution and remains retained until close
 * ({@code EXECUTION_GLOBAL}); it is not batch-owned or durable.
 */
public interface QueryResult extends AutoCloseable {}
