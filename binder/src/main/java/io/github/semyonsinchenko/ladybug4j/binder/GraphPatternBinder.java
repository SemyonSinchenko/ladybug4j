package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveSearch;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogEntryTags;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.query.ArrowDirection;
import io.github.semyonsinchenko.ladybug4j.parser.query.NodePattern;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElement;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElementChain;
import io.github.semyonsinchenko.ladybug4j.parser.query.PropertyEntry;
import io.github.semyonsinchenko.ladybug4j.parser.query.RecursiveRelPatternInfo;
import io.github.semyonsinchenko.ladybug4j.parser.query.RelPattern;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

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

  /** Native {@code ClientConfig::var_length_extend_max_depth}. */
  private static final int MAX_VARIABLE_LENGTH_DEPTH = 30;

  private static final long UINT32_MAX = 4294967295L;
  private static final int STORAGE_FWD = 0;
  private static final int STORAGE_BWD = 1;
  private static final int STORAGE_BOTH = 2;

  private final BindingState state;
  private final ExpressionBinder expressions;

  GraphPatternBinder(BindingState state, ExpressionBinder expressions) {
    this.state = state;
    this.expressions = expressions;
  }

  /**
   * The inline maps of every node and relationship bound so far, to restore once a subquery that
   * may mention them is bound: a map belongs to the clause that wrote it, so a subquery in that
   * clause's {@code WHERE} neither consumes it nor leaves its own maps behind on outer variables.
   */
  List<SavedInlineMap> saveInlineMaps() {
    List<SavedInlineMap> saved = new ArrayList<>(state.nodes.size() + state.rels.size());
    for (NodeState node : state.nodes.values()) {
      saved.add(new SavedInlineMap(node.propertyData, new LinkedHashMap<>(node.propertyData)));
    }
    for (RelState rel : state.rels.values()) {
      saved.add(new SavedInlineMap(rel.propertyData, new LinkedHashMap<>(rel.propertyData)));
    }
    return saved;
  }

  static void restoreInlineMaps(List<SavedInlineMap> saved) {
    for (SavedInlineMap map : saved) {
      map.live().clear();
      map.live().putAll(map.copy());
    }
  }

  record SavedInlineMap(
      Map<String, NodeState.PropertyData> live, Map<String, NodeState.PropertyData> copy) {}

  /**
   * Native {@code Binder::bindGraphPattern}. Nodes and relationships the pattern creates are marked
   * {@code optional} when an {@code OPTIONAL MATCH} binds it; reused nodes keep their mark.
   */
  QueryGraphState.Collection bindGraphPattern(List<PatternElement> elements, boolean optional) {
    QueryGraphState.Collection collection = new QueryGraphState.Collection();
    for (PatternElement element : elements) {
      collection.addAndMergeIfConnected(bindPatternElement(element, optional));
    }
    collection.finish();
    return collection;
  }

  private QueryGraphState bindPatternElement(PatternElement element, boolean optional) {
    String savedPathName = state.currentPathName;
    state.currentPathName = element.pathName().orElse("");
    try {
      return bindPatternElementIn(element, optional);
    } finally {
      state.currentPathName = savedPathName;
    }
  }

  private QueryGraphState bindPatternElementIn(PatternElement element, boolean optional) {
    // A path name already in scope cannot name another path (openCypher's VariableAlreadyBound);
    // native silently keeps the earlier binding.
    if (element.pathName().isPresent() && state.scope.contains(element.pathName().get())) {
      throw new BinderException(
          BINDER + "Variable " + element.pathName().get() + " already exists.", element.span());
    }
    QueryGraphState graph = new QueryGraphState();
    NodeState left = bindQueryNode(element.firstNode(), graph, optional);
    List<BoundExpression> nodeAndRels = new ArrayList<>();
    nodeAndRels.add(left.snapshot());
    for (PatternElementChain chain : element.chains()) {
      NodeState right = bindQueryNode(chain.node(), graph, optional);
      RelState rel = bindQueryRel(chain.relationship(), left, right, graph, optional);
      nodeAndRels.add(rel.snapshot());
      nodeAndRels.add(right.snapshot());
      left = right;
    }
    if (element.pathName().isPresent()) {
      String pathName = element.pathName().get();
      BoundExpression path =
          PathExpression.of(
              state.uniqueName(pathName),
              pathName,
              readPartsOf(nodeAndRels, pathName),
              pathName,
              element.span());
      state.scope.add(pathName, path);
    }
    return graph;
  }

  private NodeState bindQueryNode(NodePattern pattern, QueryGraphState graph, boolean optional) {
    String parsedName = pattern.variable().orElse("");
    NodeState node;
    if (!parsedName.isEmpty() && state.scope.contains(parsedName)) {
      BoundExpression previous = state.scope.get(parsedName);
      if (!(previous instanceof NodeExpression)) {
        throw new BinderException(
            BINDER + "Cannot bind " + parsedName + " as node pattern.", pattern.span());
      }
      node = state.nodes.get(previous.uniqueName());
      // Native binds an unwound collect(n) variable to its replacement node, ignoring labels.
      boolean replacement = state.scope.nodeReplacement(parsedName) == node;
      if (!replacement && !pattern.tableNames().isEmpty()) {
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
              pattern.span(),
              optional);
      if (!parsedName.isEmpty()) {
        state.scope.add(parsedName, node.snapshot());
      }
    }
    for (PropertyEntry entry : pattern.properties()) {
      PropertyExpression lhs =
          expressions.nodeOrRelProperty(node.snapshot(), entry.key(), pattern.span());
      BoundExpression rhs = expressions.bind(entry.value());
      expressions.requireBenchmarkType(lhs, "inline property map");
      rhs = expressions.forceCast(rhs, lhs.type());
      node.propertyData.putIfAbsent(
          CatalogNames.fold(entry.key()),
          new NodeState.PropertyData(entry.key(), rhs, pattern.span()));
    }
    graph.addNode(node);
    return node;
  }

  private static List<PropertyExpression> optionalVariable(
      List<PropertyExpression> properties, boolean optional) {
    if (!optional) {
      return properties;
    }
    List<PropertyExpression> marked = new ArrayList<>(properties.size());
    for (PropertyExpression property : properties) {
      marked.add(property.ofOptionalVariable());
    }
    return marked;
  }

  /** Native {@code Binder::createQueryNode}. */
  NodeState createQueryNode(
      String parsedName,
      List<CatalogEntry> entries,
      boolean labelled,
      SourceSpan span,
      boolean optional) {
    String uniqueName = state.uniqueName(parsedName);
    List<PropertyExpression> properties =
        optionalVariable(properties(uniqueName, parsedName, entries, span), optional);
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
    if (optional) {
      internalId = internalId.ofOptionalVariable();
    }
    // Native builds the _LABEL expression here, spending one expression ID.
    BoundExpression label = labelExpression(entries, internalId, false, span);
    NodeState node =
        new NodeState(
            uniqueName,
            parsedName,
            entries,
            labelled,
            properties,
            internalId,
            label,
            span,
            optional);
    state.nodes.put(uniqueName, node);
    return node;
  }

  private RelState bindQueryRel(
      RelPattern pattern,
      NodeState left,
      NodeState right,
      QueryGraphState graph,
      boolean optional) {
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
    if (pattern.recursive().isPresent()) {
      return bindRecursiveQueryRel(pattern, left, right, graph);
    }
    List<CatalogEntry> entries = bindRelGroupEntries(pattern.tableNames(), pattern.span());
    NodeState src = pattern.direction() == ArrowDirection.LEFT ? right : left;
    NodeState dst = pattern.direction() == ArrowDirection.LEFT ? left : right;
    boolean undirected = pattern.direction() == ArrowDirection.BOTH;
    String uniqueName = state.uniqueName(parsedName);
    List<PropertyExpression> properties =
        entries.isEmpty()
            ? List.of()
            : optionalVariable(
                properties(uniqueName, parsedName, entries, pattern.span()), optional);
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
              pattern.span(),
              optional);
      properties = List.of(internalId);
    }
    String directionVariable = undirected ? state.uniqueName(uniqueName + "_DIRECTION") : null;
    BoundExpression label = labelExpression(entries, internalId, true, pattern.span());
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
            label,
            pattern.span(),
            optional);
    state.rels.put(uniqueName, rel);
    for (PropertyEntry entry : pattern.properties()) {
      PropertyExpression lhs =
          expressions.nodeOrRelProperty(rel.snapshot(), entry.key(), pattern.span());
      BoundExpression rhs = expressions.bind(entry.value());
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
    return rel;
  }

  /** Native {@code checkWeightedShortestPathSupportedType}: the weight types it accepts. */
  private static final java.util.Set<LogicalTypeId> WEIGHT_TYPES =
      java.util.EnumSet.of(
          LogicalTypeId.INT8,
          LogicalTypeId.UINT8,
          LogicalTypeId.INT16,
          LogicalTypeId.UINT16,
          LogicalTypeId.INT32,
          LogicalTypeId.UINT32,
          LogicalTypeId.INT64,
          LogicalTypeId.UINT64,
          LogicalTypeId.DOUBLE,
          LogicalTypeId.FLOAT);

  private static void requireWeightType(LogicalType type, SourceSpan span) {
    if (!WEIGHT_TYPES.contains(type.id())) {
      throw new BinderException(
          BINDER + type + " weight type is not supported for weighted shortest path.", span);
    }
  }

  /**
   * Native {@code createRecursiveQueryRel}: bind the intermediate node and relationship in a
   * cleared scope, split the comprehension predicate, then build the outer recursive relationship
   * with the bounds, semantic and virtual length property.
   */
  private RelState bindRecursiveQueryRel(
      RelPattern pattern, NodeState left, NodeState right, QueryGraphState graph) {
    RecursiveRelPatternInfo details = pattern.recursive().orElseThrow();
    List<CatalogEntry> entries = bindRelGroupEntries(pattern.tableNames(), pattern.span());
    NodeState src = pattern.direction() == ArrowDirection.LEFT ? right : left;
    NodeState dst = pattern.direction() == ArrowDirection.LEFT ? left : right;
    boolean undirected = pattern.direction() == ArrowDirection.BOTH;
    List<CatalogEntry> nodeEntries = recursiveNodeEntries(entries, pattern.span());

    BinderScope saved = state.scope.copy();
    NodeState node;
    RelState comprehensionRel;
    BoundExpression relPredicate = null;
    BoundExpression nodePredicate = null;
    boolean emptyRecursivePattern = false;
    List<PropertyExpression> nodeProperties;
    List<PropertyExpression> relProperties;
    try {
      state.scope.clear();
      String nodeName = details.nodeName().orElse("");
      node = createQueryNode(nodeName, nodeEntries, false, pattern.span(), false);
      state.scope.add(nodeName, node.snapshot());
      nodeProperties =
          details.hasProjectionLists()
              ? projectionList(details.nodeProjections())
              : readParts(node.snapshot().properties(), pattern, true);
      comprehensionRel =
          createComprehensionRel(details.relName().orElse(""), entries, undirected, pattern.span());
      state.scope.add(comprehensionRel.variableName, comprehensionRel.snapshot());
      relProperties =
          details.hasProjectionLists()
              ? projectionList(details.relProjections())
              : readParts(nonInternal(comprehensionRel.snapshot().properties()), pattern, false);
      for (PropertyEntry entry : pattern.properties()) {
        PropertyExpression lhs =
            expressions.nodeOrRelProperty(comprehensionRel.snapshot(), entry.key(), pattern.span());
        BoundExpression rhs = expressions.bind(entry.value());
        expressions.requireBenchmarkType(lhs, "inline property map");
        rhs = expressions.implicitCast(rhs, lhs.type());
        if (relPredicate != null) {
          UnsupportedPatterns.reject(
              "several inline properties on recursive pattern " + pattern.span());
        }
        relPredicate =
            expressions.combineAnd(relPredicate, expressions.equality(lhs, rhs, pattern.span()));
      }
      if (details.where().isPresent()) {
        BoundExpression where;
        state.recursiveStepVariables = Set.of(node.uniqueName, comprehensionRel.uniqueName);
        try {
          where = expressions.bindWhere(details.where().get());
        } finally {
          state.recursiveStepVariables = Set.of();
        }
        for (BoundExpression conjunct : splitOnAnd(where)) {
          Set<String> dependent = dependentVariables(conjunct);
          boolean dependsOnNode = dependent.contains(node.uniqueName);
          boolean dependsOnRel = dependent.contains(comprehensionRel.uniqueName);
          if (dependsOnNode && dependsOnRel) {
            throw new BinderException(
                BINDER
                    + "Cannot evaluate "
                    + conjunct.render()
                    + " because it depends on both "
                    + node.variableName
                    + " and "
                    + comprehensionRel.variableName
                    + ".",
                conjunct.span());
          } else if (dependsOnNode) {
            nodePredicate = expressions.combineAnd(nodePredicate, conjunct);
          } else if (dependsOnRel) {
            relPredicate = expressions.combineAnd(relPredicate, conjunct);
          } else if (conjunct instanceof LiteralExpression literal
              && literal.value() instanceof BoundValue.BooleanValue value) {
            if (!value.value()) emptyRecursivePattern = true;
          } else {
            throw new BinderException(
                BINDER
                    + "Cannot evaluate "
                    + conjunct.render()
                    + " because it does not depend on "
                    + node.variableName
                    + " or "
                    + comprehensionRel.variableName
                    + ". Treating it as a node or relationship predicate is ambiguous.",
                conjunct.span());
          }
        }
      }
    } finally {
      state.scope.restore(saved);
    }

    List<CatalogEntry> prunedEntries = emptyRecursivePattern ? List.of() : entries;
    String parsedName = pattern.variable().orElse("");
    String uniqueName = state.uniqueName(parsedName);
    // Native builds no direction expression on the recursive relationship; the binder's pattern
    // invariant still names it, so the unique-name counter advances exactly as for a fixed rel.
    String directionVariable = undirected ? state.uniqueName(uniqueName + "_DIRECTION") : null;
    PropertyExpression relInternalId = innerId(uniqueName, parsedName, pattern.span());
    BoundExpression label = labelExpression(prunedEntries, relInternalId, true, pattern.span());
    RelState rel =
        new RelState(
            uniqueName,
            parsedName,
            prunedEntries,
            src,
            dst,
            left,
            right,
            undirected,
            directionVariable,
            List.of(),
            relInternalId,
            label,
            pattern.span(),
            false);
    // Native bindVariableLengthRelBound converts both texts first, then checks lower > upper, then
    // the maximum depth. An inverted pair that also exceeds the maximum reports the inversion.
    int lowerBound = bound(details.lowerBound(), details.span());
    int upperBound =
        details.upperBound().isEmpty()
            ? MAX_VARIABLE_LENGTH_DEPTH
            : bound(details.upperBound(), details.span());
    if (lowerBound > upperBound) {
      throw new BinderException(
          BINDER + "Lower bound of rel " + parsedName + " is greater than upperBound.",
          details.span());
    }
    if (upperBound > MAX_VARIABLE_LENGTH_DEPTH) {
      throw new BinderException(
          BINDER
              + "Upper bound of rel "
              + parsedName
              + " exceeds maximum: "
              + MAX_VARIABLE_LENGTH_DEPTH
              + ".",
          details.span());
    }
    RecursiveSearch search = RecursiveSearch.of(pattern.relType());
    // Native bindVariableLengthRelBound; Ladybug4j also requires it of the weighted kinds, whose
    // lower bound native ignores.
    if (search.shortest() && lowerBound != 1) {
      throw new BinderException(
          BINDER
              + (search.weighted()
                  ? "Lower bound of weighted shortest path must be 1."
                  : "Lower bound of shortest/all_shortest path must be 1."),
          details.span());
    }
    PropertyExpression length =
        new PropertyExpression(
            RecursiveInfo.LENGTH,
            uniqueName,
            parsedName,
            LogicalType.INT64,
            List.of(),
            null,
            pattern.span());
    Optional<PropertyExpression> weight = Optional.empty();
    Optional<PropertyExpression> cost = Optional.empty();
    if (search.weighted()) {
      PropertyExpression property =
          expressions.nodeOrRelProperty(
              comprehensionRel.snapshot(), details.weightProperty().orElseThrow(), pattern.span());
      requireWeightType(property.type(), pattern.span());
      weight = Optional.of(property);
      cost =
          Optional.of(
              new PropertyExpression(
                  RecursiveInfo.COST,
                  uniqueName,
                  parsedName,
                  LogicalType.of(LogicalTypeId.DOUBLE),
                  List.of(),
                  null,
                  pattern.span()));
    }
    rel.recursive =
        new RecursiveInfo(
            lowerBound,
            upperBound,
            PathSemantic.of(pattern.relType()),
            node.snapshot(),
            comprehensionRel.snapshot(),
            Optional.ofNullable(relPredicate),
            Optional.ofNullable(nodePredicate),
            length,
            nodeProperties,
            relProperties,
            search,
            weight,
            cost);
    state.rels.put(uniqueName, rel);
    if (!parsedName.isEmpty()) {
      state.scope.add(parsedName, rel.snapshot());
    }
    graph.addRel(rel);
    checkStorageDirection(rel);
    return rel;
  }

  /**
   * Native {@code bindRecursivePattern*ProjectionList} with {@code
   * bindProjectionListAsStructField}: each item binds in the comprehension's scope and must be a
   * property, whose name and type become a field of the element value.
   */
  private List<PropertyExpression> projectionList(
      List<io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression> items) {
    List<PropertyExpression> properties = new ArrayList<>(items.size());
    for (io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression item : items) {
      BoundExpression bound = expressions.bind(item);
      if (!(bound instanceof PropertyExpression property)) {
        throw new BinderException(
            BINDER + "Unsupported projection item " + bound.render() + " on recursive rel.",
            item.span());
      }
      properties.add(property);
    }
    return properties;
  }

  /**
   * The element properties of a recursive relationship's value without projection lists: every
   * property, as native binds it, unless every use of the relationship's variable and of its path's
   * variable reads only parts ({@link PathValueUses}); then only the properties those parts name,
   * in {@code all}'s order. A value read only in parts never shows its other fields, so leaving
   * them out changes no result and no error.
   */
  private List<PropertyExpression> readParts(
      List<PropertyExpression> all, RelPattern pattern, boolean nodes) {
    PathValueUses uses = state.pathValueUses;
    if (uses == null) {
      return all;
    }
    PathValueUses.Parts rel = uses.parts(pattern.variable().orElse(""));
    PathValueUses.Parts path = uses.parts(state.currentPathName);
    if (rel.whole() || path.whole()) {
      return all;
    }
    Set<String> read = new java.util.HashSet<>(nodes ? rel.nodeProperties() : rel.relProperties());
    read.addAll(nodes ? path.nodeProperties() : path.relProperties());
    List<PropertyExpression> result = new ArrayList<>();
    for (PropertyExpression property : all) {
      if (read.contains(property.propertyName().toUpperCase(java.util.Locale.ROOT))) {
        result.add(property);
      }
    }
    return result;
  }

  /**
   * The elements of path {@code pathName} as its value holds them: when every use of the path reads
   * only parts ({@link PathValueUses}), its nodes and fixed-length relationships keep only the
   * properties those parts name, so reading the path does not read the others; the nodes and
   * relationships themselves, bound in scope, keep every property. Recursive relationships were
   * narrowed when they were bound.
   */
  private List<BoundExpression> readPartsOf(List<BoundExpression> elements, String pathName) {
    PathValueUses uses = state.pathValueUses;
    if (uses == null) {
      return elements;
    }
    PathValueUses.Parts parts = uses.parts(pathName);
    if (parts.whole()) {
      return elements;
    }
    List<BoundExpression> result = new ArrayList<>(elements.size());
    for (BoundExpression element : elements) {
      if (element instanceof NodeExpression node) {
        List<PropertyExpression> kept = kept(node.properties(), parts.nodeProperties());
        result.add(
            new NodeExpression(
                node.uniqueName(),
                node.variableName(),
                node.entries(),
                kept,
                node.internalId(),
                BoundExpression.nodeValueType(kept),
                node.label(),
                node.alias(),
                node.span(),
                node.optional()));
      } else if (element instanceof RelExpression rel && rel.recursive().isEmpty()) {
        List<PropertyExpression> kept = kept(rel.properties(), parts.relProperties());
        result.add(
            new RelExpression(
                rel.uniqueName(),
                rel.variableName(),
                rel.entries(),
                rel.srcNodeName(),
                rel.dstNodeName(),
                rel.leftNodeName(),
                rel.rightNodeName(),
                rel.undirected(),
                rel.directionVariableName(),
                kept,
                rel.internalId(),
                BoundExpression.relValueType(kept, rel.internalId()),
                rel.label(),
                rel.recursive(),
                rel.alias(),
                rel.span(),
                rel.optional()));
      } else {
        result.add(element);
      }
    }
    return result;
  }

  /** The properties named in {@code read} (upper-case), and every internal one, in list order. */
  private static List<PropertyExpression> kept(
      List<PropertyExpression> properties, Set<String> read) {
    List<PropertyExpression> result = new ArrayList<>();
    for (PropertyExpression property : properties) {
      if (property.propertyName().startsWith("_")
          || read.contains(property.propertyName().toUpperCase(java.util.Locale.ROOT))) {
        result.add(property);
      }
    }
    return result;
  }

  /** Native {@code bindRecursivePatternRelProjectionList} without a list: internal IDs skipped. */
  private static List<PropertyExpression> nonInternal(List<PropertyExpression> properties) {
    List<PropertyExpression> result = new ArrayList<>(properties.size());
    for (PropertyExpression property : properties) {
      if (!property.isInternalId()) {
        result.add(property);
      }
    }
    return result;
  }

  /** Native {@code createNonRecursiveQueryRel} with no endpoints, for the comprehension. */
  private RelState createComprehensionRel(
      String parsedName, List<CatalogEntry> entries, boolean undirected, SourceSpan span) {
    String uniqueName = state.uniqueName(parsedName);
    List<PropertyExpression> properties =
        entries.isEmpty() ? List.of() : properties(uniqueName, parsedName, entries, span);
    PropertyExpression internalId = null;
    for (PropertyExpression property : properties) {
      if (property.propertyName().equals(PropertyExpression.INTERNAL_ID)) internalId = property;
    }
    if (internalId == null) {
      internalId = innerId(uniqueName, parsedName, span);
      properties = List.of(internalId);
    }
    String directionVariable = undirected ? state.uniqueName(uniqueName + "_DIRECTION") : null;
    BoundExpression label = labelExpression(entries, internalId, true, span);
    return RelState.comprehension(
        uniqueName,
        parsedName,
        entries,
        undirected,
        directionVariable,
        properties,
        internalId,
        label,
        span);
  }

  private static PropertyExpression innerId(String uniqueName, String parsedName, SourceSpan span) {
    return new PropertyExpression(
        PropertyExpression.INTERNAL_ID,
        uniqueName,
        parsedName,
        LogicalType.INTERNAL_ID,
        List.of(),
        null,
        span);
  }

  /** Native {@code createRecursiveQueryRel}: every source and destination node table, by ID. */
  private List<CatalogEntry> recursiveNodeEntries(List<CatalogEntry> relEntries, SourceSpan span) {
    Set<Long> ids = new TreeSet<>();
    for (CatalogEntry entry : relEntries) {
      for (CatalogEntry.RelTableInfo info :
          ((CatalogEntry.RelGroupPayload) entry.payload()).relTableInfos()) {
        ids.add(info.srcTableId());
        ids.add(info.dstTableId());
      }
    }
    List<CatalogEntry> entries = new ArrayList<>(ids.size());
    for (long id : ids) {
      CatalogEntry found = null;
      for (CatalogEntry entry : state.catalog.tables().entries()) {
        if (entry.nativeTag() == CatalogEntryTags.NODE_TABLE && entry.oid().value() == id) {
          found = entry;
          break;
        }
      }
      if (found == null) {
        throw new BinderException(BINDER + "Node table " + id + " does not exist.", span);
      }
      entries.add(found);
    }
    return entries;
  }

  /**
   * Native {@code CastString::operation} to {@code uint32}: the conversion message is the captured
   * one. The range checks happen after both texts are converted, in {@code bindRecursiveQueryRel}.
   */
  private static int bound(String text, SourceSpan span) {
    long value;
    try {
      value = Long.parseLong(text);
    } catch (NumberFormatException notANumber) {
      throw conversionFailure(text, span);
    }
    if (value < 0 || value > UINT32_MAX) {
      throw conversionFailure(text, span);
    }
    return (int) value;
  }

  /**
   * Native {@code CastString::operation} reports a failed bound conversion as a conversion
   * exception during binding, which is the client's binder stage.
   */
  private static BinderException conversionFailure(String text, SourceSpan span) {
    return new BinderException(
        "Conversion exception: Cast failed. Could not convert \"" + text + "\" to UINT32.", span);
  }

  /** Native {@code Expression::splitOnAND}: the conjuncts in native order. */
  private static List<BoundExpression> splitOnAnd(BoundExpression predicate) {
    List<BoundExpression> out = new ArrayList<>();
    splitOnAnd(predicate, out);
    return out;
  }

  private static void splitOnAnd(BoundExpression expression, List<BoundExpression> out) {
    if (expression.expressionType()
        == io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType.AND) {
      for (BoundExpression child : expression.children()) splitOnAnd(child, out);
    } else {
      out.add(expression);
    }
  }

  /**
   * Native {@code DependentVarNameCollector}: the unique names of the pattern variables an
   * expression reads. A property reads its pattern's unique name.
   */
  private static Set<String> dependentVariables(BoundExpression expression) {
    Set<String> names = new java.util.HashSet<>();
    collectDependentVariables(expression, names);
    return names;
  }

  private static void collectDependentVariables(BoundExpression expression, Set<String> out) {
    switch (expression) {
      case PropertyExpression property -> out.add(property.variableUniqueName());
      case NodeExpression node -> out.add(node.uniqueName());
      case RelExpression rel -> {
        out.add(rel.uniqueName());
        out.add(rel.srcNodeName());
        out.add(rel.dstNodeName());
      }
      case PathExpression path -> out.add(path.uniqueName());
      case BoundExpression.SubqueryExpression subquery -> {
        for (NodeExpression node : subquery.queryNodes()) {
          out.add(node.uniqueName());
        }
        if (subquery.predicate() != null) {
          collectDependentVariables(subquery.predicate(), out);
        }
      }
      case LiteralExpression _,
          io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ParameterExpression _,
          io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression
              _,
          io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression
                  .AggregateFunctionExpression
              _,
          io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LambdaExpression _,
          io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.VariableExpression _,
          io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.CaseExpression _ ->
          collectChildren(expression, out);
    }
  }

  private static void collectChildren(BoundExpression expression, Set<String> out) {
    for (BoundExpression child : expression.children()) collectDependentVariables(child, out);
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

  /**
   * Native {@code LabelFunction::rewriteFunc} over the variable's entries: a {@code STRING} literal
   * of the one table's name (the empty string for an empty graph), or {@code LABEL(_ID, labels)}
   * over a {@code STRING} list literal indexed by table ID with {@code ''} for an absent ID. A
   * relationship table OID maps to its relationship group's name. The literal takes one expression
   * ID named after its value, as native {@code createLiteralExpression} names it by {@code
   * Value::toString}, so {@code LABEL}'s unique name is {@code LABEL(<_ID>,_<k>_[P,,Q])}.
   */
  private BoundExpression labelExpression(
      List<CatalogEntry> entries,
      PropertyExpression internalId,
      boolean relationship,
      SourceSpan span) {
    if (entries.isEmpty()) {
      return stringLiteral("", span);
    }
    if (entries.size() == 1) {
      return stringLiteral(entries.getFirst().name(), span);
    }
    TreeMap<Long, String> labelsByTable = new TreeMap<>();
    for (CatalogEntry entry : entries) {
      if (relationship) {
        for (CatalogEntry.RelTableInfo info :
            ((CatalogEntry.RelGroupPayload) entry.payload()).relTableInfos()) {
          labelsByTable.put(info.relTableOid(), entry.name());
        }
      } else {
        labelsByTable.put(entry.oid().value(), entry.name());
      }
    }
    long maxTableId = labelsByTable.isEmpty() ? 0 : labelsByTable.lastKey();
    List<io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant> labels =
        new ArrayList<>((int) maxTableId + 1);
    for (long tableId = 0; tableId <= maxTableId; tableId++) {
      labels.add(state.constants.encode(labelsByTable.getOrDefault(tableId, "")));
    }
    BoundValue.StringListValue value = new BoundValue.StringListValue(labels);
    LiteralExpression list =
        new LiteralExpression(
            state.uniqueName(value.render()),
            value,
            LogicalType.list(LogicalType.STRING),
            null,
            span);
    return new ScalarFunctionExpression(
        io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType.FUNCTION,
        io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry.LABEL,
        List.of(internalId, list),
        LogicalType.STRING,
        false,
        null,
        span);
  }

  private BoundExpression stringLiteral(String text, SourceSpan span) {
    return new LiteralExpression(
        state.uniqueName(text),
        new BoundValue.StringValue(state.constants.encode(text)),
        LogicalType.STRING,
        null,
        span);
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
