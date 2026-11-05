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

  /** Set once a variable-length pattern's recursive details are bound; null otherwise. */
  RecursiveInfo recursive;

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

  /** The intermediate relationship of a recursive comprehension, which has no endpoints. */
  static RelState comprehension(
      String uniqueName,
      String variableName,
      List<CatalogEntry> entries,
      boolean undirected,
      String directionVariableName,
      List<PropertyExpression> properties,
      PropertyExpression internalId,
      SourceSpan span) {
    RelState rel =
        new RelState(
            uniqueName,
            variableName,
            entries,
            null,
            null,
            null,
            null,
            undirected,
            directionVariableName,
            properties,
            internalId,
            span);
    return rel;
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
        src == null ? "" : src.uniqueName,
        dst == null ? "" : dst.uniqueName,
        left == null ? "" : left.uniqueName,
        right == null ? "" : right.uniqueName,
        undirected,
        directionVariableName,
        properties,
        internalId,
        java.util.Optional.ofNullable(recursive),
        alias,
        referenceSpan);
  }

  boolean isSelfLoop() {
    return src != null && dst != null && src.uniqueName.equals(dst.uniqueName);
  }
}
