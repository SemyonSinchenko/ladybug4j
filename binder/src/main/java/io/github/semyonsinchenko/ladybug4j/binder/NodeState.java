package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A node pattern while its statement binds. Native mutates {@code NodeExpression} entries on
 * variable reuse and label pruning; Ladybug4j keeps that mutation here and publishes immutable
 * {@link NodeExpression} snapshots. Properties are fixed when the node is created, exactly as the
 * native expression keeps the property set of its creation-time entries.
 */
final class NodeState {

  final String uniqueName;
  final String variableName;
  final List<PropertyExpression> properties;
  final PropertyExpression internalId;

  /** The complete native NODE value type; the property set is fixed at creation. */
  final LogicalType nodeType;

  /** Native {@code LabelFunction::rewriteFunc}'s expression for {@code _LABEL}. */
  final BoundExpression label;

  final SourceSpan span;

  /** Whether the creating pattern named labels (native {@code getOriginalLabels} non-empty). */
  final boolean labelled;

  /** Whether an {@code OPTIONAL MATCH} created the node, so it may be null-extended. */
  final boolean optional;

  List<CatalogEntry> entries;

  /** Native {@code propertyDataExprs}: inline map values by case-folded property name. */
  final Map<String, PropertyData> propertyData = new LinkedHashMap<>();

  NodeState(
      String uniqueName,
      String variableName,
      List<CatalogEntry> entries,
      boolean labelled,
      List<PropertyExpression> properties,
      PropertyExpression internalId,
      BoundExpression label,
      SourceSpan span,
      boolean optional) {
    this.uniqueName = uniqueName;
    this.variableName = variableName;
    this.entries = new ArrayList<>(entries);
    this.labelled = labelled;
    this.properties = List.copyOf(properties);
    this.internalId = internalId;
    this.nodeType = BoundExpression.nodeValueType(this.properties);
    this.label = label;
    this.span = span;
    this.optional = optional;
  }

  NodeExpression snapshot() {
    return snapshot(null, span);
  }

  /** The current state as a reference with {@code alias} at {@code referenceSpan}. */
  NodeExpression snapshot(String alias, SourceSpan referenceSpan) {
    return new NodeExpression(
        uniqueName,
        variableName,
        entries,
        properties,
        internalId,
        nodeType,
        label,
        alias,
        referenceSpan,
        optional);
  }

  /** One inline property map value: the property name as written and its cast value. */
  record PropertyData(String propertyName, BoundExpression value, SourceSpan patternSpan) {}
}
