package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import java.util.List;
import java.util.Set;

/**
 * Path tracking of recursive relationships: which recursive extends must record their path
 * elements, and the two virtual {@code LIST(INTERNAL_ID)} columns a tracking extend outputs,
 * native's invisible {@code pathNodeIDs} and {@code pathEdgeIDs} variables.
 *
 * <p>A recursive relationship is tracked when its value is used: the relationship itself, or a
 * named path containing it, appears in an expression the plan evaluates. {@code length} rewrites to
 * the {@code _LENGTH} property while binding, so it leaves no value behind and tracks nothing.
 *
 * <p>Lifetime: stateless utility.
 */
public final class PathTracking {

  /** The intermediate node IDs column of a tracking extend. */
  static final String NODE_IDS = "_PATH_NODE_IDS";

  /** The relationship IDs column of a tracking extend. */
  static final String REL_IDS = "_PATH_REL_IDS";

  private PathTracking() {}

  public static PropertyExpression nodeIds(RelExpression rel) {
    return column(rel, NODE_IDS);
  }

  public static PropertyExpression relIds(RelExpression rel) {
    return column(rel, REL_IDS);
  }

  private static PropertyExpression column(RelExpression rel, String name) {
    return new PropertyExpression(
        name,
        rel.uniqueName(),
        rel.variableName(),
        LogicalType.list(LogicalType.INTERNAL_ID),
        List.of(),
        null,
        rel.span());
  }

  /**
   * Native {@code RecursiveInfo::nodeCopy}: a second intermediate node over the same tables, the
   * far endpoint of the relationship build side's extension. It binds nothing else.
   */
  public static NodeExpression nodeCopy(NodeExpression node) {
    String uniqueName = node.uniqueName() + "_COPY";
    PropertyExpression internalId =
        new PropertyExpression(
            PropertyExpression.INTERNAL_ID,
            uniqueName,
            node.variableName(),
            LogicalType.INTERNAL_ID,
            node.internalId().infos(),
            null,
            node.span());
    return new NodeExpression(
        uniqueName,
        node.variableName(),
        node.entries(),
        List.of(),
        internalId,
        node.nodeType(),
        node.label(),
        null,
        node.span());
  }

  /**
   * The comprehension's relationship with endpoints: a forward extension goes from {@code node},
   * the source, to {@code copy}; a backward one from {@code node}, the destination.
   */
  public static RelExpression endpointRel(
      RelExpression rel, NodeExpression node, NodeExpression copy, ExtendDirection direction) {
    String src = direction == ExtendDirection.BWD ? copy.uniqueName() : node.uniqueName();
    String dst = direction == ExtendDirection.BWD ? node.uniqueName() : copy.uniqueName();
    return new RelExpression(
        rel.uniqueName(),
        rel.variableName(),
        rel.entries(),
        src,
        dst,
        src,
        dst,
        false,
        null,
        rel.properties(),
        rel.internalId(),
        rel.relType(),
        rel.label(),
        rel.recursive(),
        null,
        rel.span());
  }

  /**
   * Adds to {@code out} the unique name of every recursive relationship whose value {@code
   * expression} uses, directly or through a named path.
   */
  public static void collectTracked(BoundExpression expression, Set<String> out) {
    if (expression instanceof RelExpression rel && rel.isRecursive()) {
      out.add(rel.uniqueName());
      return;
    }
    if (expression instanceof PathExpression path) {
      for (BoundExpression element : path.elements()) {
        if (element instanceof RelExpression rel && rel.isRecursive()) {
          out.add(rel.uniqueName());
        }
      }
      return;
    }
    for (BoundExpression child : expression.children()) {
      collectTracked(child, out);
    }
  }
}
