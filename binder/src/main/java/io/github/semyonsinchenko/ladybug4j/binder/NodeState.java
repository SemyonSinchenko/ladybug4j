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

  /**
   * The tables the node binds: its creation entries, replaced or extended by a later labelled
   * mention, then narrowed by label pruning.
   */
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
        currentProperties(),
        currentInternalId(),
        nodeType,
        label,
        alias,
        referenceSpan,
        optional);
  }

  /**
   * {@code property} of this node, bound while the patterns could still change, with the infos of
   * the node's current snapshot: the internal ID's or the same-named property's.
   */
  PropertyExpression republish(PropertyExpression property) {
    PropertyExpression current = null;
    if (property.uniqueName().equals(internalId.uniqueName())) {
      current = currentInternalId();
    } else {
      for (PropertyExpression candidate : currentProperties()) {
        if (candidate.uniqueName().equals(property.uniqueName())) {
          current = candidate;
          break;
        }
      }
    }
    return current == null || current.infos().equals(property.infos())
        ? property
        : property.withInfos(current.infos());
  }

  /**
   * The internal ID with one info per table the node binds, so a node labelled at a later mention
   * is estimated as one labelled at its first, and a node that label pruning narrowed is priced,
   * counted and fetched over the tables its scans read rather than every table its labels name. A
   * node pruned to no table (its pattern plans to an empty result) keeps the creation-time infos.
   */
  private PropertyExpression currentInternalId() {
    if (entries.isEmpty() || sameTables(internalId.infos())) {
      return internalId;
    }
    List<PropertyInfo> current = new ArrayList<>(entries.size());
    for (CatalogEntry entry : entries) {
      current.add(new PropertyInfo(entry.oid().value(), false, false, -1));
    }
    return internalId.withInfos(current);
  }

  /**
   * The properties with their infos restricted to the tables the node binds: the set stays the
   * creation-time one, but a table the node no longer binds is never read, and a property over more
   * tables than the node binds could not be fetched where the node is a neighbour. A property none
   * of whose tables remains keeps its infos.
   */
  private List<PropertyExpression> currentProperties() {
    if (entries.isEmpty() || sameTables(internalId.infos())) {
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
    for (CatalogEntry entry : entries) {
      if (entry.oid().value() == tableId) {
        return true;
      }
    }
    return false;
  }

  private boolean sameTables(List<PropertyInfo> infos) {
    boolean same = infos.size() == entries.size();
    for (int i = 0; same && i < infos.size(); i++) {
      same = infos.get(i).tableId() == entries.get(i).oid().value();
    }
    return same;
  }

  /** One inline property map value: the property name as written and its cast value. */
  record PropertyData(String propertyName, BoundExpression value, SourceSpan patternSpan) {}
}
