package io.github.semyonsinchenko.ladybug4j.binder;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code binder} contract catalog: exactly one support entry for every public contract type of
 * this module.
 */
public final class BinderContracts {

  /** Root contract of every bound statement. */
  public static final SupportEntry BOUND_STATEMENT =
      placeholder(
          "binder",
          "BoundStatement",
          "LBJ-binder-bound-statement",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Root contract of every bound expression. */
  public static final SupportEntry BOUND_EXPRESSION =
      placeholder(
          "binder",
          "BoundExpression",
          "LBJ-binder-bound-expression",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Query-graph contract. */
  public static final SupportEntry QUERY_GRAPH =
      placeholder(
          "binder", "QueryGraph", "LBJ-binder-query-graph", Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Callable rejection path for recursive-path binding. */
  public static final SupportEntry RECURSIVE_PATH =
      placeholder("binder", "RecursivePath", "LBJ-binder-recursive-path");

  private BinderContracts() {}

  /** Every {@code binder} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(BOUND_STATEMENT, BOUND_EXPRESSION, QUERY_GRAPH, RECURSIVE_PATH);
  }
}
