package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code RecursiveInfo} of a recursive relationship: the bound bounds, path semantic, the
 * comprehension's intermediate node and relationship, the predicates split out of the comprehension
 * {@code WHERE}, and the virtual {@code _LENGTH} property the {@code length} rewrite returns.
 *
 * <p>The intermediate node's entries are the recursive node's tables, the union of every source and
 * destination table of the relationship tables. The intermediate relationship's entries are the
 * relationship tables. Both are bound in a cleared scope and are not part of the query graph.
 *
 * <p>The value of the recursive relationship (change 114) is a {@code RECURSIVE_REL} whose {@code
 * _NODES} elements carry the intermediate node's base fields and {@code nodeProperties}, and whose
 * {@code _RELS} elements carry the relationship's base fields and {@code relProperties}: every
 * property, or exactly the comprehension's projection lists when it has them, in list order, as
 * native {@code createRecursiveQueryRel} binds them. {@code valueType} is that type, built once.
 *
 * <p>A shortest-path kind (change 152) records its {@link RecursiveSearch}; a weighted one also the
 * {@code WSHORTEST} weight, a property of the intermediate relationship, and the virtual {@code
 * _COST} property, native's hidden {@code <name>_cost} column, that {@code cost} returns.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record RecursiveInfo(
    int lowerBound,
    int upperBound,
    PathSemantic semantic,
    NodeExpression node,
    RelExpression rel,
    Optional<BoundExpression> relPredicate,
    Optional<BoundExpression> nodePredicate,
    PropertyExpression length,
    List<PropertyExpression> nodeProperties,
    List<PropertyExpression> relProperties,
    LogicalType valueType,
    RecursiveSearch search,
    Optional<PropertyExpression> weight,
    Optional<PropertyExpression> cost) {

  public RecursiveInfo {
    if (lowerBound < 0) throw new IllegalArgumentException("lowerBound");
    if (upperBound < lowerBound) throw new IllegalArgumentException("upperBound");
    Objects.requireNonNull(semantic, "semantic");
    Objects.requireNonNull(node, "node");
    Objects.requireNonNull(rel, "rel");
    Objects.requireNonNull(relPredicate, "relPredicate");
    Objects.requireNonNull(nodePredicate, "nodePredicate");
    Objects.requireNonNull(length, "length");
    if (!length.propertyName().equals(LENGTH)) {
      throw new IllegalArgumentException("the length property is " + LENGTH);
    }
    nodeProperties = List.copyOf(nodeProperties);
    relProperties = List.copyOf(relProperties);
    Objects.requireNonNull(valueType, "valueType");
    Objects.requireNonNull(search, "search");
    Objects.requireNonNull(weight, "weight");
    Objects.requireNonNull(cost, "cost");
    if (search.weighted() != weight.isPresent() || weight.isPresent() != cost.isPresent()) {
      throw new IllegalArgumentException("a weighted search carries its weight and cost");
    }
    if (cost.isPresent() && !cost.get().propertyName().equals(COST)) {
      throw new IllegalArgumentException("the cost property is " + COST);
    }
  }

  /** The recursive details with the value type built from the projected properties. */
  public RecursiveInfo(
      int lowerBound,
      int upperBound,
      PathSemantic semantic,
      NodeExpression node,
      RelExpression rel,
      Optional<BoundExpression> relPredicate,
      Optional<BoundExpression> nodePredicate,
      PropertyExpression length,
      List<PropertyExpression> nodeProperties,
      List<PropertyExpression> relProperties) {
    this(
        lowerBound,
        upperBound,
        semantic,
        node,
        rel,
        relPredicate,
        nodePredicate,
        length,
        nodeProperties,
        relProperties,
        RecursiveSearch.VARIABLE_LENGTH,
        Optional.empty(),
        Optional.empty());
  }

  /** The recursive details of a search kind, with the value type built from the properties. */
  public RecursiveInfo(
      int lowerBound,
      int upperBound,
      PathSemantic semantic,
      NodeExpression node,
      RelExpression rel,
      Optional<BoundExpression> relPredicate,
      Optional<BoundExpression> nodePredicate,
      PropertyExpression length,
      List<PropertyExpression> nodeProperties,
      List<PropertyExpression> relProperties,
      RecursiveSearch search,
      Optional<PropertyExpression> weight,
      Optional<PropertyExpression> cost) {
    this(
        lowerBound,
        upperBound,
        semantic,
        node,
        rel,
        relPredicate,
        nodePredicate,
        length,
        nodeProperties,
        relProperties,
        LogicalType.recursiveRel(
            BoundExpression.nodeValueType(nodeProperties),
            BoundExpression.relValueType(relProperties, rel.internalId())),
        search,
        weight,
        cost);
  }

  /** The {@code _NODES} element type: the intermediate node value. */
  public LogicalType nodeValueType() {
    return BoundExpression.pathElementType(valueType, 0);
  }

  /** The {@code _RELS} element type: the relationship value. */
  public LogicalType relValueType() {
    return BoundExpression.pathElementType(valueType, 1);
  }

  /** Native {@code InternalKeyword::LENGTH}. */
  public static final String LENGTH = "_LENGTH";

  /** The virtual property of a weighted shortest path's total weight. */
  public static final String COST = "_COST";

  /** The catalog IDs of the recursive relationship's inner tables, in entry order. */
  public List<Long> relTableIds() {
    List<Long> ids = new ArrayList<>(rel.entries().size());
    for (CatalogEntry entry : rel.entries()) {
      ids.add(entry.oid().value());
    }
    return List.copyOf(ids);
  }
}
