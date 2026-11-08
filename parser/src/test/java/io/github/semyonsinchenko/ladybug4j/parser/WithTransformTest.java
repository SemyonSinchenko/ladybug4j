package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionBody;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionItem;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryPart;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Query parts closed by {@code WITH}, and the star item of {@code RETURN *} and {@code WITH *}. */
class WithTransformTest {

  private static UnsupportedSyntaxException reject(String query) {
    return assertThrows(UnsupportedSyntaxException.class, () -> Parser.parseQuery(query));
  }

  @Test
  void twoParts() {
    String query =
        "MATCH (a:Person) WITH a, a.ID AS id WHERE id > 1 MATCH (a)-[:knows]->(b:Person) RETURN"
            + " b.ID";
    SingleQuery single = Parsed.single(query);
    assertEquals(1, single.queryParts().size());
    QueryPart part = single.queryParts().get(0);
    assertEquals(1, part.readingClauses().size());
    assertTrue(part.readingClauses().get(0) instanceof MatchClause);
    List<ProjectionItem> items = part.withProjection().items();
    assertEquals(2, items.size());
    assertEquals("a", items.get(0).requireExpression().rawName());
    assertEquals(Optional.empty(), items.get(0).alias());
    assertEquals("a.ID", items.get(1).requireExpression().rawName());
    assertEquals(Optional.of("id"), items.get(1).alias());
    assertEquals("id > 1", part.withWhere().orElseThrow().rawName());
    assertEquals("MATCH (a:Person) WITH a, a.ID AS id WHERE id > 1", part.span().textOf(query));
    assertEquals(1, single.readingClauses().size());
    assertEquals("b.ID", Parsed.projection(single).items().get(0).requireExpression().rawName());
  }

  @Test
  void projectionModifiersInWith() {
    ProjectionBody body =
        Parsed.single(
                "MATCH (a:Person) WITH DISTINCT a.ID AS id ORDER BY id DESC SKIP 1 LIMIT 2"
                    + " RETURN id")
            .queryParts()
            .get(0)
            .withProjection();
    assertTrue(body.distinct());
    assertEquals(1, body.items().size());
    assertEquals(1, body.orderBy().size());
    assertFalse(body.orderBy().get(0).ascending());
    assertEquals("id", body.orderBy().get(0).expression().rawName());
    assertEquals(
        new LiteralValue.Int64Value(1),
        ((ParsedLiteralExpression) body.skip().orElseThrow()).value());
    assertEquals(
        new LiteralValue.Int64Value(2),
        ((ParsedLiteralExpression) body.limit().orElseThrow()).value());
  }

  @Test
  void severalWithParts() {
    SingleQuery single =
        Parsed.single("MATCH (a:Person) WITH a WITH a AS b MATCH (b)-->(c) WITH c RETURN c.ID");
    assertEquals(3, single.queryParts().size());
    assertEquals(1, single.queryParts().get(0).readingClauses().size());
    assertEquals(0, single.queryParts().get(1).readingClauses().size());
    assertEquals(
        Optional.of("b"), single.queryParts().get(1).withProjection().items().get(0).alias());
    assertEquals(1, single.queryParts().get(2).readingClauses().size());
    assertTrue(single.readingClauses().isEmpty());
  }

  @Test
  void unaliasedWithItemIsSyntax() {
    ProjectionItem item =
        Parsed.single("MATCH (a:Person) WITH a.ID RETURN 1")
            .queryParts()
            .get(0)
            .withProjection()
            .items()
            .get(0);
    assertEquals(Optional.empty(), item.alias());
    assertEquals("a.ID", item.requireExpression().rawName());
  }

  @Test
  void queryEndingWithWithIsASyntaxError() {
    ParserException failure =
        assertThrows(ParserException.class, () -> Parser.parseQuery("MATCH (a:Person) WITH a"));
    assertEquals(1, failure.line());
    assertEquals(23, failure.offset());
  }

  @Test
  void starProjectionIsAStarItem() {
    String returnStar = "MATCH (a:Person) RETURN *";
    ProjectionItem star = Parsed.projection(Parsed.single(returnStar)).items().get(0);
    assertEquals(ProjectionItem.Kind.STAR, star.kind());
    assertEquals("*", star.span().textOf(returnStar));

    String withStar = "MATCH (a:Person) WITH *, a.ID AS id RETURN *";
    List<ProjectionItem> items =
        Parsed.single(withStar).queryParts().get(0).withProjection().items();
    assertEquals(2, items.size());
    assertEquals(ProjectionItem.Kind.STAR, items.get(0).kind());
    assertEquals("*", items.get(0).span().textOf(withStar));
    assertEquals(withStar.indexOf('*'), items.get(0).span().startOffset());
    assertEquals(ProjectionItem.Kind.EXPRESSION, items.get(1).kind());
    assertEquals(Optional.of("id"), items.get(1).alias());
    ProjectionItem finalStar = Parsed.projection(Parsed.single(withStar)).items().get(0);
    assertEquals(withStar.lastIndexOf('*'), finalStar.span().startOffset());
  }

  @Test
  void aStarItemHasNoExpression() {
    ProjectionItem star = Parsed.projection(Parsed.single("MATCH (a) RETURN *")).items().get(0);
    assertTrue(star.expression().isEmpty());
    assertThrows(IllegalStateException.class, star::requireExpression);
  }

  @Test
  void propertyStarStaysUnsupported() {
    String query = "MATCH (a:Person) RETURN a.*";
    UnsupportedSyntaxException failure = reject(query);
    assertEquals(UnsupportedSyntax.STAR_PROPERTY_LOOKUP, failure.feature());
    assertEquals(".*", failure.span().textOf(query));
  }

  @Test
  void unsupportedStructureInsideAWithPart() {
    String[][] cases = {
      {"OPTIONAL MATCH (a) WITH a RETURN a", "OPTIONAL_MATCH", "OPTIONAL MATCH (a)"},
      {"MATCH (a) WITH a UNWIND [1] AS x RETURN x", "UNWIND", "UNWIND [1] AS x"},
      {"UNWIND [1] AS x WITH x AS y RETURN y", "UNWIND", "UNWIND [1] AS x"},
      {"MATCH (a) WITH a CALL show_tables() RETURN name", "IN_QUERY_CALL", "CALL show_tables()"},
      {
        "MATCH (a)-[e* SHORTEST 1..2]->(b) WITH b RETURN b",
        "RECURSIVE_RELATIONSHIP",
        "-[e* SHORTEST 1..2]->"
      },
      {"MATCH (a) WITH a RETURN a UNION MATCH (b) RETURN b", "UNION", "UNION MATCH (b) RETURN b"},
      {"MATCH (a) SET a.x = 1 WITH a RETURN a", "SET_CLAUSE", "SET a.x = 1"},
    };
    for (String[] c : cases) {
      UnsupportedSyntaxException failure = reject(c[0]);
      assertEquals(c[1], failure.feature().stableName(), c[0]);
      assertEquals(c[2], failure.span().textOf(c[0]), c[0]);
    }
  }
}
