package io.github.semyonsinchenko.ladybug4j.binder;

/**
 * Root of every bound statement (native {@code BoundStatement}): its result schema and the catalog
 * and function-registry versions it was bound against.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public sealed interface BoundStatement permits BoundRegularQuery {

  /** The output columns. */
  BoundStatementResult statementResult();

  /** The binding inputs a later execution must still match. */
  BindingDependencies dependencies();
}
