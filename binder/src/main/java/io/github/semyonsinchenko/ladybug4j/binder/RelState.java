package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A relationship pattern while its statement binds; see {@link NodeState}. */
final class RelState {

  final String uniqueName;
  final String variableName;
  final NodeState src;
  final NodeState left;
  final NodeState right;
  final boolean undirected;
  final String directionVariableName;
  final List<PropertyExpression> properties;
  final PropertyExpression internalId;
  final SourceSpan span;

  List<CatalogEntry> entries;

  /** Replaced by the self-loop rewrite. */
  NodeState dst;

  final Map<String, NodeState.PropertyData> propertyData = new LinkedHashMap<>();

  RelState(
      String uniqueName,
      String variableName,
      List<CatalogEntry> entries,
      NodeState src,
      NodeState dst,
      NodeState left,
      NodeState right,
      boolean undirected,
      String directionVariableName,
      List<PropertyExpression> properties,
      PropertyExpression internalId,
      SourceSpan span) {
    this.uniqueName = uniqueName;
    this.variableName = variableName;
    this.entries = new ArrayList<>(entries);
    this.src = src;
    this.dst = dst;
    this.left = left;
    this.right = right;
    this.undirected = undirected;
    this.directionVariableName = directionVariableName;
    this.properties = List.copyOf(properties);
    this.internalId = internalId;
    this.span = span;
  }

  RelExpression snapshot() {
    return snapshot(null, span);
  }

  /** The current state as a reference with {@code alias} at {@code referenceSpan}. */
  RelExpression snapshot(String alias, SourceSpan referenceSpan) {
    return new RelExpression(
        uniqueName,
        variableName,
        entries,
        src.uniqueName,
        dst.uniqueName,
        left.uniqueName,
        right.uniqueName,
        undirected,
        directionVariableName,
        properties,
        internalId,
        alias,
        referenceSpan);
  }

  boolean isSelfLoop() {
    return src.uniqueName.equals(dst.uniqueName);
  }
}
