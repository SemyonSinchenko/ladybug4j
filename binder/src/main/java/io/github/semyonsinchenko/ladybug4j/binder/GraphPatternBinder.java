package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryTags;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogNames;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.query.ArrowDirection;
import io.github.semyonsinchenko.ladybug4j.parser.query.NodePattern;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElement;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElementChain;
import io.github.semyonsinchenko.ladybug4j.parser.query.PropertyEntry;
import io.github.semyonsinchenko.ladybug4j.parser.query.RelPattern;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of native {@code bind_graph_pattern.cpp} at {@code v0.22.1}: node and relationship patterns,
 * label resolution, shared variables, inline property maps, and query-graph merging.
 *
 * <p>Expression IDs follow the native call order: a pattern element binds its first node, then for
 * every chain the right node before the relationship. Creating a node or relationship consumes its
 * unique-name ID and one more for the label literal native {@code LabelFunction::rewriteFunc}
 * builds; an undirected relationship consumes its {@code _DIRECTION} variable's ID in between.
 */
final class GraphPatternBinder {

  private static final String BINDER = ExpressionBinder.BINDER;
  private static final int STORAGE_FWD = 0;
  private static final int STORAGE_BWD = 1;
  private static final int STORAGE_BOTH = 2;

  private final BindingState state;
  private final ExpressionBinder expressions;

  GraphPatternBinder(BindingState state, ExpressionBinder expressions) {
    this.state = state;
    this.expressions = expressions;
  }

  /** Native {@code Binder::bindGraphPattern}. */
  QueryGraphState.Collection bindGraphPattern(List<PatternElement> elements) {
    QueryGraphState.Collection collection = new QueryGraphState.Collection();
    for (PatternElement element : elements) {
      collection.addAndMergeIfConnected(bindPatternElement(element));
    }
    collection.finish();
    return collection;
  }

  private QueryGraphState bindPatternElement(PatternElement element) {
    QueryGraphState graph = new QueryGraphState();
    NodeState left = bindQueryNode(element.firstNode(), graph);
    for (PatternElementChain chain : element.chains()) {
      NodeState right = bindQueryNode(chain.node(), graph);
      bindQueryRel(chain.relationship(), left, right, graph);
      left = right;
    }
    return graph;
  }

  private NodeState bindQueryNode(NodePattern pattern, QueryGraphState graph) {
    String parsedName = pattern.variable().orElse("");
    NodeState node;
    if (!parsedName.isEmpty() && state.scope.contains(parsedName)) {
      BoundExpression previous = state.scope.get(parsedName);
      if (!(previous instanceof NodeExpression)) {
        throw new BinderException(
            BINDER + "Cannot bind " + parsedName + " as node pattern.", pattern.span());
      }
      node = state.nodes.get(previous.uniqueName());
      if (!pattern.tableNames().isEmpty()) {
        List<CatalogEntry> other = bindNodeTableEntries(pattern.tableNames(), pattern.span());
        if (!node.labelled) {
          // Native replaces the entries of a node first bound without labels (issue #696).
          node.entries = new ArrayList<>(other);
        } else {
          for (CatalogEntry entry : other) {
            if (node.entries.stream().noneMatch(e -> e.oid().equals(entry.oid()))) {
              node.entries.add(entry);
            }
          }
        }
        state.scope.refresh(node.snapshot());
      }
    } else {
      node =
          createQueryNode(
              parsedName,
              bindNodeTableEntries(pattern.tableNames(), pattern.span()),
              !pattern.tableNames().isEmpty(),
              pattern.span());
      if (!parsedName.isEmpty()) {
        state.scope.add(parsedName, node.snapshot());
      }
    }
    for (PropertyEntry entry : pattern.properties()) {
      PropertyExpression lhs =
          expressions.nodeOrRelProperty(node.snapshot(), entry.key(), pattern.span());
      BoundExpression rhs = expressions.bind(entry.value());
      ExpressionBinder.requireNotResultOnly(rhs, "inline property map value");
      expressions.requireBenchmarkType(lhs, "inline property map");
      rhs = expressions.forceCast(rhs, lhs.type());
      node.propertyData.putIfAbsent(
          CatalogNames.fold(entry.key()),
          new NodeState.PropertyData(entry.key(), rhs, pattern.span()));
    }
    graph.addNode(node);
    return node;
  }

  /** Native {@code Binder::createQueryNode}. */
  NodeState createQueryNode(
      String parsedName, List<CatalogEntry> entries, boolean labelled, SourceSpan span) {
    String uniqueName = state.uniqueName(parsedName);
    List<PropertyExpression> properties = properties(uniqueName, parsedName, entries, span);
    List<PropertyInfo> idInfos = new ArrayList<>();
    for (CatalogEntry entry : entries) {
      idInfos.add(new PropertyInfo(entry.oid().value(), false, false, -1));
    }
    PropertyExpression internalId =
        new PropertyExpression(
            PropertyExpression.INTERNAL_ID,
            uniqueName,
            parsedName,
            LogicalType.INTERNAL_ID,
            idInfos,
            null,
            span);
    // The label expression native builds for every node is a literal with its own ID.
    state.uniqueName("");
    NodeState node =
        new NodeState(uniqueName, parsedName, entries, labelled, properties, internalId, span);
    state.nodes.put(uniqueName, node);
    return node;
  }

  private void bindQueryRel(
      RelPattern pattern, NodeState left, NodeState right, QueryGraphState graph) {
    String parsedName = pattern.variable().orElse("");
    if (!parsedName.isEmpty() && state.scope.contains(parsedName)) {
      BoundExpression previous = state.scope.get(parsedName);
      if (previous.type().id() != LogicalTypeId.REL) {
        throw new BinderException(
            BINDER
                + previous.render()
                + " has data type "
                + previous.type()
                + " but REL was expected.",
            pattern.span());
      }
      throw new BinderException(
          BINDER
              + "Bind relationship "
              + parsedName
              + " to relationship with same name is not supported.",
          pattern.span());
    }
    List<CatalogEntry> entries = bindRelGroupEntries(pattern.tableNames(), pattern.span());
    NodeState src = pattern.direction() == ArrowDirection.LEFT ? right : left;
    NodeState dst = pattern.direction() == ArrowDirection.LEFT ? left : right;
    boolean undirected = pattern.direction() == ArrowDirection.BOTH;
    String uniqueName = state.uniqueName(parsedName);
    List<PropertyExpression> properties =
        entries.isEmpty() ? List.of() : properties(uniqueName, parsedName, entries, pattern.span());
    PropertyExpression internalId = null;
    for (PropertyExpression property : properties) {
      if (property.propertyName().equals(PropertyExpression.INTERNAL_ID)) {
        internalId = property;
      }
    }
    if (internalId == null) {
      internalId =
          new PropertyExpression(
              PropertyExpression.INTERNAL_ID,
              uniqueName,
              parsedName,
              LogicalType.INTERNAL_ID,
              List.of(),
              null,
              pattern.span());
      properties = List.of(internalId);
    }
    String directionVariable = undirected ? state.uniqueName(uniqueName + "_DIRECTION") : null;
    state.uniqueName("");
    RelState rel =
        new RelState(
            uniqueName,
            parsedName,
            entries,
            src,
            dst,
            left,
            right,
            undirected,
            directionVariable,
            properties,
            internalId,
            pattern.span());
    state.rels.put(uniqueName, rel);
    for (PropertyEntry entry : pattern.properties()) {
      PropertyExpression lhs =
          expressions.nodeOrRelProperty(rel.snapshot(), entry.key(), pattern.span());
      BoundExpression rhs = expressions.bind(entry.value());
      ExpressionBinder.requireNotResultOnly(rhs, "inline property map value");
      expressions.requireBenchmarkType(lhs, "inline property map");
      rhs = expressions.implicitCast(rhs, lhs.type());
      rel.propertyData.putIfAbsent(
          CatalogNames.fold(entry.key()),
          new NodeState.PropertyData(entry.key(), rhs, pattern.span()));
    }
    if (!parsedName.isEmpty()) {
      state.scope.add(parsedName, rel.snapshot());
    }
    graph.addRel(rel);
    checkStorageDirection(rel);
  }

  /**
   * Native {@code checkRelDirectionTypeAgainstStorageDirection} over the rel's extend directions.
   */
  private static void checkStorageDirection(RelState rel) {
    boolean forward = true;
    boolean backward = true;
    for (CatalogEntry entry : rel.entries) {
      int direction = ((CatalogEntry.RelGroupPayload) entry.payload()).storageDirectionCode();
      forward &= direction == STORAGE_FWD || direction == STORAGE_BOTH;
      backward &= direction == STORAGE_BWD || direction == STORAGE_BOTH;
    }
    String name = rel.variableName;
    if (!forward && !backward) {
      throw new BinderException(
          BINDER
              + "There are no common storage directions among the rel tables matched by pattern '"
              + name
              + "' (some tables have storage direction 'fwd' while others have storage direction"
              + " 'bwd'). Scanning different tables matching the same pattern in different"
              + " directions is currently unsupported.",
          rel.span);
    }
    if (!rel.undirected && !forward) {
      throw new BinderException(
          BINDER
              + "Querying table matched in rel pattern '"
              + name
              + "' with bwd-only storage direction isn't supported.",
          rel.span);
    }
    if (rel.undirected && !(forward && backward)) {
      throw new BinderException(
          BINDER
              + "Undirected rel pattern '"
              + name
              + "' has at least one matched rel table with storage type 'fwd' or 'bwd'."
              + " Undirected rel patterns are only supported if every matched rel table has"
              + " storage type 'both'.",
          rel.span);
    }
  }

  /** Native {@code bindNodeTableEntries}: none means every node table; results sort by table ID. */
  private List<CatalogEntry> bindNodeTableEntries(List<String> names, SourceSpan span) {
    Map<Long, CatalogEntry> entries = new LinkedHashMap<>();
    if (names.isEmpty()) {
      for (CatalogEntry entry : state.catalog.tables().entries()) {
        if (entry.nativeTag() == CatalogEntryTags.NODE_TABLE) {
          entries.put(entry.oid().value(), entry);
        }
      }
    } else {
      for (String name : names) {
        int dot = name.indexOf('.');
        if (dot >= 0) {
          throw new BinderException(
              "Runtime exception: No database named " + name.substring(0, dot) + ".", span);
        }
        CatalogEntry entry = state.catalog.tables().entryByName(name);
        if (entry == null) {
          throw new BinderException(BINDER + "Table " + name + " does not exist.", span);
        }
        if (entry.nativeTag() != CatalogEntryTags.NODE_TABLE) {
          throw new BinderException(
              BINDER + "Cannot bind " + entry.name() + " as a node pattern label.", span);
        }
        entries.put(entry.oid().value(), entry);
      }
    }
    for (CatalogEntry entry : entries.values()) {
      if (((CatalogEntry.NodeTablePayload) entry.payload()).partitioning() != null) {
        UnsupportedPatterns.reject("partitioned node table " + entry.name());
      }
    }
    return sortedById(entries);
  }

  /** Native {@code bindRelGroupEntries}: none means every relationship group. */
  private List<CatalogEntry> bindRelGroupEntries(List<String> names, SourceSpan span) {
    Map<Long, CatalogEntry> entries = new LinkedHashMap<>();
    if (names.isEmpty()) {
      for (CatalogEntry entry : state.catalog.tables().entries()) {
        if (entry.nativeTag() == CatalogEntryTags.REL_GROUP) {
          entries.put(entry.oid().value(), entry);
        }
      }
    } else {
      for (String name : names) {
        if (name.indexOf('.') >= 0) {
          UnsupportedPatterns.reject("attached-database relationship type " + name);
        }
        CatalogEntry entry = state.catalog.tables().entryByName(name);
        if (entry == null) {
          throw new BinderException(BINDER + "Table " + name + " does not exist.", span);
        }
        if (entry.nativeTag() != CatalogEntryTags.REL_GROUP) {
          throw new BinderException(
              BINDER + "Cannot bind " + entry.name() + " as a relationship pattern label.", span);
        }
        entries.put(entry.oid().value(), entry);
      }
    }
    return sortedById(entries);
  }

  private static List<CatalogEntry> sortedById(Map<Long, CatalogEntry> entries) {
    List<CatalogEntry> sorted = new ArrayList<>(entries.values());
    sorted.sort(Comparator.comparing(CatalogEntry::oid));
    return sorted;
  }

  /**
   * Native {@code getPropertyNames} and {@code createPropertyExpression}: every property of the
   * entries in table order, deduplicated case-insensitively with the first spelling, typed by
   * native {@code combineTypes} over the tables that define it. Types without a {@link LogicalType}
   * form (nested and decimal) are marked {@code ANY} and rejected only when the property is used.
   */
  private static List<PropertyExpression> properties(
      String uniqueName, String parsedName, List<CatalogEntry> entries, SourceSpan span) {
    Map<String, String> names = new LinkedHashMap<>();
    for (CatalogEntry entry : entries) {
      for (CatalogEntry.PropertyDefinition definition :
          entry.payload().properties().definitions()) {
        names.putIfAbsent(CatalogNames.fold(definition.name()), definition.name());
      }
    }
    List<PropertyExpression> properties = new ArrayList<>();
    for (String name : names.values()) {
      List<PropertyInfo> infos = new ArrayList<>();
      LogicalType combined = null;
      boolean unmappable = false;
      for (CatalogEntry entry : entries) {
        CatalogEntry.PropertyDefinition definition = definition(entry, name);
        boolean primaryKey =
            entry.payload() instanceof CatalogEntry.NodeTablePayload node
                && node.primaryKeyName().equals(name);
        if (definition == null) {
          infos.add(new PropertyInfo(entry.oid().value(), false, primaryKey, -1));
          continue;
        }
        infos.add(new PropertyInfo(entry.oid().value(), true, primaryKey, definition.propertyId()));
        LogicalType type = definition.type().type();
        if (combined == null) {
          combined = type;
        } else if (isParameterized(combined) || isParameterized(type)) {
          // Differing parameterized declarations have no common type here.
          unmappable |= !combined.equals(type);
        } else {
          combined = LogicalType.of(combineTypes(combined.id(), type.id()));
        }
      }
      LogicalType type = unmappable ? LogicalType.ANY : combined;
      properties.add(new PropertyExpression(name, uniqueName, parsedName, type, infos, null, span));
    }
    return properties;
  }

  private static CatalogEntry.PropertyDefinition definition(CatalogEntry entry, String name) {
    for (CatalogEntry.PropertyDefinition definition : entry.payload().properties().definitions()) {
      if (CatalogNames.equal(definition.name(), name)) {
        return definition;
      }
    }
    return null;
  }

  private static boolean isParameterized(LogicalType type) {
    return type.extraTypeInfo() != LogicalType.None.NONE;
  }

  /** Native {@code LogicalTypeUtils::combineTypes} for two types without extra information. */
  private static LogicalTypeId combineTypes(LogicalTypeId left, LogicalTypeId right) {
    if (left == LogicalTypeId.STRING || right == LogicalTypeId.STRING) {
      return LogicalTypeId.STRING;
    }
    LogicalTypeId result = CastRules.tryGetMaxLogicalType(left, right);
    return result == null ? LogicalTypeId.STRING : result;
  }

  /** The current snapshot of a node pattern by unique name. */
  NodeExpression node(String uniqueName) {
    return state.nodes.get(uniqueName).snapshot();
  }

  /** The current snapshot of a relationship pattern by unique name. */
  RelExpression rel(String uniqueName) {
    return state.rels.get(uniqueName).snapshot();
  }
}
