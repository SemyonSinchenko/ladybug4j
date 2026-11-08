package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionBody;
import io.github.semyonsinchenko.ladybug4j.parser.query.SortItem;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** RETURN projection bodies of benchmark queries 1, 5, 11, 17, and 21. */
class ProjectionTransformTest {

  private static List<String> rawNames(ProjectionBody body) {
    return body.items().stream().map(item -> item.requireExpression().rawName()).toList();
  }

  @Test
  void query01UnaliasedItems() {
    ProjectionBody body = Parsed.projection(Parsed.benchmark(1));
    assertFalse(body.distinct());
    assertEquals(List.of("p.firstName", "p.lastName"), rawNames(body));
    assertTrue(body.items().stream().allMatch(item -> item.alias().isEmpty()));
    assertTrue(body.orderBy().isEmpty() && body.skip().isEmpty() && body.limit().isEmpty());
  }

  @Test
  void query05DistinctWithLimit() {
    ProjectionBody body = Parsed.projection(Parsed.benchmark(5));
    assertTrue(body.distinct());
    assertEquals(2, body.items().size());
    assertEquals(
        new LiteralValue.Int64Value(10),
        ((ParsedLiteralExpression) body.limit().orElseThrow()).value());
  }

  @Test
  void query11OrderByDescendingWithLimit() {
    ProjectionBody body = Parsed.projection(Parsed.benchmark(11));
    assertEquals(2, body.items().size());
    assertEquals(Optional.of("num_e"), body.items().get(0).alias());
    assertEquals("COUNT(DISTINCT p.ID)", body.items().get(0).requireExpression().rawName());
    assertEquals(1, body.orderBy().size());
    SortItem key = body.orderBy().get(0);
    assertFalse(key.ascending());
    assertEquals("num_e", key.expression().rawName());
    assertEquals(
        new LiteralValue.Int64Value(1),
        ((ParsedLiteralExpression) body.limit().orElseThrow()).value());
  }

  @Test
  void query17CountStarAlias() {
    ProjectionBody body = Parsed.projection(Parsed.benchmark(17));
    assertEquals(Optional.empty(), body.items().get(0).alias());
    assertEquals(Optional.of("tag_count"), body.items().get(1).alias());
    assertEquals(
        "COUNT_STAR",
        ((ParsedFunctionExpression) body.items().get(1).requireExpression()).functionName());
    assertEquals("tag_count", body.orderBy().get(0).expression().rawName());
  }

  @Test
  void query21AliasedAggregateComparison() {
    ProjectionBody body = Parsed.projection(Parsed.benchmark(21));
    assertEquals(1, body.items().size());
    assertEquals(Optional.of("liked"), body.items().get(0).alias());
    assertEquals("COUNT(p.ID) > 0", body.items().get(0).requireExpression().rawName());
  }

  @Test
  void perKeyDirectionsSkipAndLimitStayExpressions() {
    ProjectionBody body =
        Parsed.projection(
            Parsed.single(
                "MATCH (p) RETURN p.f AS f, p.l AS l ORDER BY f ASC, l DESCENDING, f ASCENDING, l"
                    + " SKIP 2 LIMIT 3"));
    assertEquals(
        List.of(true, false, true, true),
        body.orderBy().stream().map(SortItem::ascending).toList());
    assertEquals(
        new LiteralValue.Int64Value(2),
        ((ParsedLiteralExpression) body.skip().orElseThrow()).value());
    assertEquals(
        new LiteralValue.Int64Value(3),
        ((ParsedLiteralExpression) body.limit().orElseThrow()).value());
  }
}
