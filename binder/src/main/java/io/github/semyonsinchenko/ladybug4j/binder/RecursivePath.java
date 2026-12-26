package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;

/**
 * Path-value admission: the checks a named path or a recursive relationship variable must pass
 * where its value is used, run after every native binder check of the expression.
 *
 * <p>Native counterpart: the recursive pattern surface of {@code src/include/binder}. A path value
 * is admitted only over directed segments, without a field two segments declare with different
 * types, and with every node and relationship value inside it evaluable by the node and
 * relationship value rule. {@code length} rewrites to the path length before these checks run, so
 * it needs no value.
 */
public final class RecursivePath {

  private RecursivePath() {}

  /**
   * Rejects every path value in {@code expression} that the declared tranche does not admit, with
   * {@code LBJ-binder-unsupported-types}. Node and relationship pattern values outside a path are
   * left to the node and relationship value checks.
   */
  static void requireEvaluable(BoundExpression expression, String use) {
    if (expression instanceof PathExpression path) {
      requirePath(path, use);
    } else if (expression instanceof RelExpression rel && rel.isRecursive()) {
      requireRecursive(rel, rel.render(), use);
    } else {
      for (BoundExpression child : expression.children()) {
        requireEvaluable(child, use);
      }
    }
  }

  private static void requirePath(PathExpression path, String use) {
    RelExpression undirected = path.undirectedSegment();
    if (undirected != null) {
      UnsupportedTypes.reject(
          "path value "
              + path.render()
              + " over the undirected pattern "
              + undirected.render()
              + " used as "
              + use);
    }
    if (path.conflict() != null) {
      UnsupportedTypes.reject(path.conflict() + ", used as " + use);
    }
    for (BoundExpression element : path.elements()) {
      if (element instanceof NodeExpression node) {
        QueryBinder.requireEvaluableValue(
            use, node.variableName(), node.properties(), node.entries());
      } else if (element instanceof RelExpression rel && rel.isRecursive()) {
        requireRecursive(rel, path.render(), use);
      } else if (element instanceof RelExpression rel) {
        QueryBinder.requireEvaluableValue(use, rel.variableName(), rel.properties(), rel.entries());
      } else {
        throw new IllegalStateException("a path element is a node or relationship pattern");
      }
    }
  }

  /** A recursive relationship's intermediate node and relationship values. */
  private static void requireRecursive(RelExpression rel, String value, String use) {
    if (rel.undirected()) {
      UnsupportedTypes.reject(
          "path value "
              + value
              + " over the undirected pattern "
              + rel.render()
              + " used as "
              + use);
    }
    RecursiveInfo info = rel.recursive().orElseThrow();
    QueryBinder.requireEvaluableValue(use, value, info.nodeProperties(), info.node().entries());
    QueryBinder.requireEvaluableValue(use, value, info.relProperties(), info.rel().entries());
  }
}
