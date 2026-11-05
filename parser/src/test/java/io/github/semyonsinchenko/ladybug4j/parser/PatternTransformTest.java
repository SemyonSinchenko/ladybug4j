package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.ArrowDirection;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.parser.query.NodePattern;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElement;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryRelType;
import io.github.semyonsinchenko.ladybug4j.parser.query.RecursiveRelPatternInfo;
import io.github.semyonsinchenko.ladybug4j.parser.query.RelPattern;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Match-clause and graph-pattern transformation over benchmark shapes. */
class PatternTransformTest {

  @Test
  void query03InlinePropertyMapAndTwoElements() {
    MatchClause match = Parsed.match(Parsed.benchmark(3));
    assertEquals(MatchClauseType.MATCH, match.matchClauseType());
    assertTrue(match.where().isEmpty());
    assertEquals(2, match.patternElements().size());
    NodePattern post = match.patternElements().get(0).firstNode();
    assertEquals(Optional.of("post"), post.variable());
    assertEquals(List.of("Post"), post.tableNames());
    assertEquals(1, post.properties().size());
    assertEquals("ID", post.properties().get(0).key());
    ParsedLiteralExpression id = (ParsedLiteralExpression) post.properties().get(0).value();
    assertEquals(new LiteralValue.Int64Value(962077547172L), id.value());
    assertEquals("962077547172", id.rawName());
    assertEquals(Optional.of("person"), match.patternElements().get(1).firstNode().variable());
  }

  @Test
  void query07ConnectedChainAndSharedVariable() {
    MatchClause match = Parsed.match(Parsed.benchmark(7));
    assertEquals(2, match.patternElements().size());
    PatternElement chain = match.patternElements().get(0);
    assertEquals(3, chain.chains().size());
    assertEquals(
        List.of(ArrowDirection.LEFT, ArrowDirection.RIGHT, ArrowDirection.RIGHT),
        chain.chains().stream().map(c -> c.relationship().direction()).toList());
    assertEquals(
        List.of("c", "post", "t"),
        chain.chains().stream().map(c -> c.node().variable().orElseThrow()).toList());
    assertEquals(List.of("commentHasCreator"), chain.chains().get(0).relationship().tableNames());
    PatternElement second = match.patternElements().get(1);
    assertEquals(Optional.of("c"), second.firstNode().variable());
    assertTrue(second.firstNode().tableNames().isEmpty(), "a repeated variable is not merged");
    assertEquals(Optional.of("place"), second.chains().get(0).node().variable());
  }

  @Test
  void query14AnonymousNodesAndStringProperty() {
    PatternElement element = Parsed.match(Parsed.benchmark(14)).patternElements().get(0);
    NodePattern tag = element.chains().get(0).node();
    NodePattern tagClass = element.chains().get(1).node();
    assertEquals(Optional.empty(), tag.variable());
    assertEquals(List.of("Tag"), tag.tableNames());
    assertEquals(Optional.empty(), tagClass.variable());
    assertEquals(List.of("Tagclass"), tagClass.tableNames());
    assertEquals("name", tagClass.properties().get(0).key());
    assertEquals(
        new LiteralValue.StringValue("Athlete"),
        ((ParsedLiteralExpression) tagClass.properties().get(0).value()).value());
  }

  @Test
  void query22ThreeElementsReuseVariables() {
    MatchClause match = Parsed.match(Parsed.benchmark(22));
    assertEquals(
        List.of("p", "c", "c"),
        match.patternElements().stream().map(e -> e.firstNode().variable().orElseThrow()).toList());
    assertEquals(
        Optional.of("p"), match.patternElements().get(2).chains().get(0).node().variable());
  }

  @Test
  void query30ChainClosesOnASharedVariable() {
    MatchClause match = Parsed.match(Parsed.benchmark(30));
    PatternElement second = match.patternElements().get(1);
    assertEquals(2, second.chains().size());
    assertEquals(Optional.of("creator"), second.chains().get(1).node().variable());
    assertTrue(second.chains().get(1).node().tableNames().isEmpty());
  }

  @Test
  void anonymousRelationshipsHaveNoGeneratedVariable() {
    RelPattern rel =
        Parsed.match(Parsed.benchmark(1)).patternElements().get(0).chains().get(0).relationship();
    assertEquals(Optional.empty(), rel.variable());
    assertEquals(List.of("personIsLocatedIn"), rel.tableNames());
    assertEquals(ArrowDirection.RIGHT, rel.direction());
    assertEquals(QueryRelType.NON_RECURSIVE, rel.relType());
  }

  @Test
  void undirectedRelationshipWithVariableTypesAndProperties() {
    RelPattern rel =
        Parsed.match(Parsed.single("MATCH (a)-[r:knows|:likes {since: 2010}]-(b) RETURN r"))
            .patternElements()
            .get(0)
            .chains()
            .get(0)
            .relationship();
    assertEquals(Optional.of("r"), rel.variable());
    assertEquals(List.of("knows", "likes"), rel.tableNames());
    assertEquals(ArrowDirection.BOTH, rel.direction());
    assertEquals("since", rel.properties().get(0).key());
  }

  @Test
  void labelsQualifiedNamesAndParenthesizedElements() {
    NodePattern node =
        Parsed.match(Parsed.single("MATCH ((a:Person:db.Place)-->()) RETURN a"))
            .patternElements()
            .get(0)
            .firstNode();
    assertEquals(List.of("Person", "db.Place"), node.tableNames());
  }

  // Variable-length relationships and named paths (change 111).

  private static RelPattern recursive(String query) {
    PatternElement element = Parsed.match(Parsed.single(query)).patternElements().get(0);
    RelPattern rel = element.chains().get(0).relationship();
    assertTrue(rel.recursive().isPresent(), "expected recursive info");
    return rel;
  }

  @Test
  void rangeFormsFollowNativeBoundDefaults() {
    record Case(String pattern, String lower, String upper) {}
    List<Case> cases =
        List.of(
            new Case("-[e:R*]->", "1", ""),
            new Case("-[e:R*2]->", "2", "2"),
            new Case("-[e:R*..3]->", "1", "3"),
            new Case("-[e:R*2..]->", "2", ""),
            new Case("-[e:R*1..3]->", "1", "3"));
    for (Case c : cases) {
      RelPattern rel = recursive("MATCH (a)" + c.pattern() + "(b) RETURN b");
      assertEquals(QueryRelType.VARIABLE_LENGTH_WALK, rel.relType(), c.pattern());
      assertEquals(c.lower(), rel.recursive().orElseThrow().lowerBound(), c.pattern());
      assertEquals(c.upper(), rel.recursive().orElseThrow().upperBound(), c.pattern());
      assertEquals(Optional.of("e"), rel.variable());
      assertEquals(List.of("R"), rel.tableNames());
      assertEquals(Optional.empty(), rel.recursive().orElseThrow().relName());
      assertTrue(rel.recursive().orElseThrow().comprehensionSpan().isEmpty());
    }
  }

  @Test
  void pathSemanticsComeFromTheKeyword() {
    assertEquals(
        QueryRelType.VARIABLE_LENGTH_TRAIL,
        recursive("MATCH (a)-[e:R* TRAIL 1..2]->(b) RETURN b").relType());
    assertEquals(
        QueryRelType.VARIABLE_LENGTH_ACYCLIC,
        recursive("MATCH (a)-[e:R* ACYCLIC 1..2]->(b) RETURN b").relType());
  }

  @Test
  void recursiveComprehensionRecordsVariablesPredicateAndNoProjections() {
    RecursiveRelPatternInfo info =
        recursive("MATCH (a)-[:R*1..3 (r, n | WHERE r.w > 1 AND n.x = 2)]->(b) RETURN b")
            .recursive()
            .orElseThrow();
    assertEquals(Optional.of("r"), info.relName());
    assertEquals(Optional.of("n"), info.nodeName());
    assertTrue(info.where().isPresent());
    assertFalse(info.hasProjectionLists());
    assertTrue(info.relProjections().isEmpty());
    assertTrue(info.nodeProjections().isEmpty());
    assertTrue(info.comprehensionSpan().isPresent());
  }

  @Test
  void recursiveComprehensionKeepsProjectionListsForTheBinder() {
    RecursiveRelPatternInfo info =
        recursive("MATCH (a)-[:R*1..2 (r, n | WHERE r.w > 1 | {r.w}, {n.x})]->(b) RETURN b")
            .recursive()
            .orElseThrow();
    assertTrue(info.hasProjectionLists());
    assertEquals(1, info.relProjections().size());
    assertEquals(1, info.nodeProjections().size());
  }

  @Test
  void namedPathCarriesItsVariable() {
    PatternElement element =
        Parsed.match(
                Parsed.single("MATCH p = (a:Person)-[:knows*1..2]->(b:Person) RETURN length(p)"))
            .patternElements()
            .get(0);
    assertEquals(Optional.of("p"), element.pathName());
    assertTrue(element.chains().get(0).relationship().recursive().isPresent());
    PatternElement anonymous =
        Parsed.match(Parsed.single("MATCH (a)-[:knows]->(b) RETURN b")).patternElements().get(0);
    assertTrue(anonymous.pathName().isEmpty());
  }
}
