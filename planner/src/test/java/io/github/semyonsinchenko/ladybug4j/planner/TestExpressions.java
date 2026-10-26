package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryId;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryKind;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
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
        new CatalogEntry.NodeTablePayload(properties, "ID", List.of(), false, 0, "", 0, null, null);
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
    return new NodeExpression(
        uniqueName,
        rawName,
        List.of(nodeTable("T" + tableId, tableId)),
        List.of(
            property(uniqueName, rawName, "ID", LogicalType.INT64, tableId),
            property(uniqueName, rawName, "name", LogicalType.STRING, tableId)),
        internalId(uniqueName, rawName, tableId),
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
        uniqueName, new BoundValue.Int64Value(value), LogicalType.INT64, null, SPAN);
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
}
