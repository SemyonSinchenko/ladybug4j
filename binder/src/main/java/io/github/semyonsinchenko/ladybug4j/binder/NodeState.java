package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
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

  /**
   * The tables the node's labels name: its creation entries, replaced or extended by a later
   * labelled mention. Label pruning narrows {@link #entries} only.
   */
  List<CatalogEntry> labelledEntries;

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
    this.labelledEntries = List.copyOf(entries);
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
        currentProperties(),
        currentInternalId(),
        nodeType,
        label,
        alias,
        referenceSpan,
        optional);
  }

  /**
   * The internal ID with one info per table the node's labels name, so a node labelled at a later
   * mention is estimated as one labelled at its first. Label pruning, which does not depend on the
   * order of the patterns, keeps the creation-time infos.
   */
  private PropertyExpression currentInternalId() {
    if (sameTables(internalId.infos())) {
      return internalId;
    }
    List<PropertyInfo> current = new ArrayList<>(labelledEntries.size());
    for (CatalogEntry entry : labelledEntries) {
      current.add(new PropertyInfo(entry.oid().value(), false, false, -1));
    }
    return internalId.withInfos(current);
  }

  /**
   * The properties with their infos restricted to the labelled tables: the set stays the
   * creation-time one, but a table the node no longer binds is never read, and a property over more
   * tables than the node binds could not be fetched where the node is a neighbour. A property none
   * of whose tables remains keeps its infos.
   */
  private List<PropertyExpression> currentProperties() {
    if (sameTables(internalId.infos())) {
      return properties;
    }
    List<PropertyExpression> current = new ArrayList<>(properties.size());
    for (PropertyExpression property : properties) {
      List<PropertyInfo> kept = new ArrayList<>();
      for (PropertyInfo info : property.infos()) {
        if (binds(info.tableId())) {
          kept.add(info);
        }
      }
      current.add(
          kept.isEmpty() || kept.size() == property.infos().size()
              ? property
              : property.withInfos(kept));
    }
    return current;
  }

  private boolean binds(long tableId) {
    for (CatalogEntry entry : labelledEntries) {
      if (entry.oid().value() == tableId) {
        return true;
      }
    }
    return false;
  }

  private boolean sameTables(List<PropertyInfo> infos) {
    boolean same = infos.size() == labelledEntries.size();
    for (int i = 0; same && i < infos.size(); i++) {
      same = infos.get(i).tableId() == labelledEntries.get(i).oid().value();
    }
    return same;
  }

  /** One inline property map value: the property name as written and its cast value. */
  record PropertyData(String propertyName, BoundExpression value, SourceSpan patternSpan) {}
}
