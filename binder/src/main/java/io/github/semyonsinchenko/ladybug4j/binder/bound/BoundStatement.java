package io.github.semyonsinchenko.ladybug4j.binder.bound;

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

  /**
   * The parameter names of the statement in source order of first occurrence, each with the type of
   * the value it was bound with ({@code ANY} for an untyped null). A later execution reuses the
   * statement's plan only when its values have exactly these types.
   */
  ParameterSignature parameterSignature();

  /**
   * Whether binding read a parameter value, as a parameter {@code SKIP}/{@code LIMIT} does; such a
   * statement binds and plans again for every execution, as native's baked parameters do.
   */
  boolean valueDependent();
}
