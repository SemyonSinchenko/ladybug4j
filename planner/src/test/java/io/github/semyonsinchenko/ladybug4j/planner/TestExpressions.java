package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraphCollection;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryId;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryKind;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.SubqueryType;
import java.util.List;
import java.util.Map;

/**
 * Hand-built bound expressions for planner unit tests, which cannot read catalog fixtures (the
 * catalog-backed planner tests live in {@code :main}).
 */
final class TestExpressions {

  static final SourceSpan SPAN = new SourceSpan(0, 0, 1, 0);
  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private TestExpressions() {}

  static CatalogEntry nodeTable(String name, long tableId) {
    CatalogEntry.PropertyCollection properties =
        new CatalogEntry.PropertyCollection(0, 0, List.of(), Map.of());
    CatalogEntry.NodeTablePayload payload =
        new CatalogEntry.NodeTablePayload(
            "", properties, "ID", List.of(), false, 0, "", 0, null, null);
    return new CatalogEntry(
        0, CatalogEntryKind.TABLE, name, new CatalogEntryId(tableId), false, 0, payload);
  }

  static PropertyExpression internalId(String nodeUniqueName, String rawName, long tableId) {
    return new PropertyExpression(
        PropertyExpression.INTERNAL_ID,
        nodeUniqueName,
        rawName,
        LogicalType.INTERNAL_ID,
        List.of(new PropertyInfo(tableId, false, false, -1)),
        null,
        SPAN);
  }

  static PropertyExpression property(
      String nodeUniqueName, String rawName, String name, LogicalType type, long tableId) {
    return new PropertyExpression(
        name,
        nodeUniqueName,
        rawName,
        type,
        List.of(new PropertyInfo(tableId, true, name.equals("ID"), 1)),
        null,
        SPAN);
  }

  /** A single-table node with an {@code ID} (INT64, primary key) and a {@code name} property. */
  static NodeExpression node(String uniqueName, String rawName, long tableId) {
    List<PropertyExpression> properties =
        List.of(
            property(uniqueName, rawName, "ID", LogicalType.INT64, tableId),
            property(uniqueName, rawName, "name", LogicalType.STRING, tableId));
    return new NodeExpression(
        uniqueName,
        rawName,
        List.of(nodeTable("T" + tableId, tableId)),
        properties,
        internalId(uniqueName, rawName, tableId),
        BoundExpression.nodeValueType(properties),
        new LiteralExpression(
            uniqueName, new BoundValue.NullValue(), LogicalType.STRING, null, SPAN),
        null,
        SPAN);
  }

  /** A directed rel {@code src -> dst} over one rel table stored in both directions. */
  static RelExpression rel(
      String uniqueName, NodeExpression src, NodeExpression dst, long tableId) {
    CatalogEntry.PropertyCollection properties =
        new CatalogEntry.PropertyCollection(0, 0, List.of(), Map.of());
    long srcTable = src.entries().getFirst().oid().value();
    long dstTable = dst.entries().getFirst().oid().value();
    CatalogEntry.RelGroupPayload payload =
        new CatalogEntry.RelGroupPayload(
            "",
            properties,
            0,
            0,
            2,
            "",
            false,
            List.of(new CatalogEntry.RelTableInfo(srcTable, dstTable, tableId + 100, 0, 0)),
            0,
            false,
            0);
    CatalogEntry entry =
        new CatalogEntry(
            0,
            CatalogEntryKind.TABLE,
            "R" + tableId,
            new CatalogEntryId(tableId),
            false,
            0,
            payload);
    PropertyExpression internalId =
        new PropertyExpression(
            PropertyExpression.INTERNAL_ID,
            uniqueName,
            "",
            LogicalType.INTERNAL_ID,
            List.of(new PropertyInfo(tableId, false, false, -1)),
            null,
            SPAN);
    return new RelExpression(
        uniqueName,
        "",
        List.of(entry),
        src.uniqueName(),
        dst.uniqueName(),
        src.uniqueName(),
        dst.uniqueName(),
        false,
        null,
        List.of(internalId),
        internalId,
        BoundExpression.relValueType(List.of(internalId), internalId),
        new LiteralExpression("", new BoundValue.NullValue(), LogicalType.STRING, null, SPAN),
        java.util.Optional.empty(),
        null,
        SPAN);
  }

  /**
   * A variable-length relationship over the same rel table as {@link #rel}, with {@code node} as
   * its intermediate recursive node and the virtual {@code _LENGTH} property.
   */
  static RelExpression recursiveRel(
      String uniqueName,
      NodeExpression src,
      NodeExpression dst,
      NodeExpression node,
      long tableId,
      int lowerBound,
      int upperBound,
      PathSemantic semantic) {
    return recursiveRel(
        uniqueName, src, dst, node, tableId, lowerBound, upperBound, semantic, null);
  }

  static RelExpression recursiveRel(
      String uniqueName,
      NodeExpression src,
      NodeExpression dst,
      NodeExpression node,
      long tableId,
      int lowerBound,
      int upperBound,
      PathSemantic semantic,
      BoundExpression nodePredicate) {
    RelExpression base = rel(uniqueName, src, dst, tableId);
    PropertyExpression length =
        new PropertyExpression(
            RecursiveInfo.LENGTH, uniqueName, "", LogicalType.INT64, List.of(), null, SPAN);
    RecursiveInfo info =
        new RecursiveInfo(
            lowerBound,
            upperBound,
            semantic,
            node,
            base,
            java.util.Optional.empty(),
            java.util.Optional.ofNullable(nodePredicate),
            length,
            node.properties(),
            List.of());
    return new RelExpression(
        uniqueName,
        base.variableName(),
        base.entries(),
        src.uniqueName(),
        dst.uniqueName(),
        src.uniqueName(),
        dst.uniqueName(),
        false,
        null,
        base.properties(),
        base.internalId(),
        base.relType(),
        base.label(),
        java.util.Optional.of(info),
        null,
        SPAN);
  }

  static PropertyExpression prop(NodeExpression node, String name) {
    for (PropertyExpression property : node.properties()) {
      if (property.propertyName().equals(name)) {
        return property;
      }
    }
    throw new IllegalArgumentException(name);
  }

  static LiteralExpression int64(String uniqueName, long value) {
    return new LiteralExpression(
        uniqueName, BoundValue.IntegerValue.int64(value), LogicalType.INT64, null, SPAN);
  }

  static ScalarFunctionExpression comparison(
      ExpressionType type, BoundExpression left, BoundExpression right) {
    var overload =
        REGISTRY
            .lookup(type.name())
            .orElseThrow()
            .matchScalar(List.of(left.type().id(), right.type().id()));
    return new ScalarFunctionExpression(
        type, overload, List.of(left, right), LogicalType.BOOL, true, null, SPAN);
  }

  static ScalarFunctionExpression isNotNull(BoundExpression child) {
    var overload = REGISTRY.lookup("IS_NOT_NULL").orElseThrow().overloads().getFirst();
    return new ScalarFunctionExpression(
        ExpressionType.IS_NOT_NULL, overload, List.of(child), LogicalType.BOOL, false, null, SPAN);
  }

  static AggregateFunctionExpression count(BoundExpression child, boolean distinct) {
    var overload =
        REGISTRY.lookup("COUNT").orElseThrow().matchAggregate(List.of(child.type().id()), distinct);
    return new AggregateFunctionExpression(
        "COUNT(" + (distinct ? "DISTINCT " : "") + child.uniqueName() + ")",
        overload,
        List.of(child),
        null,
        SPAN);
  }

  /**
   * An {@code EXISTS} subquery over {@code graph}, named and projected as the binder names it:
   * {@code COUNT_STAR() > 0} under the subquery's unique name.
   */
  static SubqueryExpression exists(String uniqueName, String rawName, QueryGraph graph) {
    var countStarOverload =
        REGISTRY.lookup("COUNT_STAR").orElseThrow().matchAggregate(List.of(), false);
    AggregateFunctionExpression countStar =
        new AggregateFunctionExpression(
            uniqueName + "_COUNT_STAR", countStarOverload, List.of(), null, SPAN);
    ScalarFunctionExpression projection =
        comparison(ExpressionType.GREATER_THAN, countStar, int64(uniqueName + "_0", 0))
            .withUniqueName(uniqueName);
    return new SubqueryExpression(
        uniqueName,
        rawName,
        SubqueryType.EXISTS,
        new QueryGraphCollection(List.of(graph)),
        null,
        countStar,
        projection,
        null,
        SPAN);
  }
}
