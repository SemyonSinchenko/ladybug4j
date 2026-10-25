package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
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
  final SourceSpan span;

  /** Whether the creating pattern named labels (native {@code getOriginalLabels} non-empty). */
  final boolean labelled;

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
      SourceSpan span) {
    this.uniqueName = uniqueName;
    this.variableName = variableName;
    this.entries = new ArrayList<>(entries);
    this.labelled = labelled;
    this.properties = List.copyOf(properties);
    this.internalId = internalId;
    this.span = span;
  }

  NodeExpression snapshot() {
    return snapshot(null, span);
  }

  /** The current state as a reference with {@code alias} at {@code referenceSpan}. */
  NodeExpression snapshot(String alias, SourceSpan referenceSpan) {
    return new NodeExpression(
        uniqueName, variableName, entries, properties, internalId, alias, referenceSpan);
  }

  /** One inline property map value: the property name as written and its cast value. */
  record PropertyData(String propertyName, BoundExpression value, SourceSpan patternSpan) {}
}
