package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;

/** Stable operator descriptions for trace reasons: type and native print expressions. */
final class Describe {

  private Describe() {}

  static String operator(LogicalOperator operator) {
    return operator.type().printName() + "[" + operator.printExpressions() + "]";
  }
}
