package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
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

  /** The complete native REL value type; the property set is fixed at creation. */
  final LogicalType relType;

  /** Native {@code LabelFunction::rewriteFunc}'s expression for {@code _LABEL}. */
  final BoundExpression label;

  final SourceSpan span;

  /** Whether an {@code OPTIONAL MATCH} created the relationship, so it may be null-extended. */
  final boolean optional;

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
      BoundExpression label,
      SourceSpan span,
      boolean optional) {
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
    this.relType = BoundExpression.relValueType(this.properties, internalId);
    this.label = label;
    this.span = span;
    this.optional = optional;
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
      BoundExpression label,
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
            label,
            span,
            false);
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
        relType,
        label,
        java.util.Optional.ofNullable(recursive),
        alias,
        referenceSpan,
        optional);
  }

  boolean isSelfLoop() {
    return src != null && dst != null && src.uniqueName.equals(dst.uniqueName);
  }
}
