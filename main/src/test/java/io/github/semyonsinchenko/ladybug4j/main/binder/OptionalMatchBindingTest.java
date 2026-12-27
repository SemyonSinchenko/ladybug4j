package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.ReadingClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Binding of {@code OPTIONAL MATCH} clauses over the benchmark catalog. */
class OptionalMatchBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static BoundStatement bindStatement(Statement parsed) {
    return Binder.bind(parsed, TestSchemas.benchmark(), REGISTRY, TestConstants.evaluator());
  }

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery) bindStatement(BinderFixtures.parse(query));
  }

  private static List<NormalizedQueryPart> parts(String query) {
    return bind(query).singleQueries().getFirst().queryParts();
  }

  private static List<BoundMatchClause> clauses(NormalizedQueryPart part) {
    return part.readingClauses().stream().map(BoundMatchClause.class::cast).toList();
  }

  private static NodeExpression node(BoundMatchClause clause, String variable) {
    return clause.collection().graphs().stream()
        .flatMap(graph -> graph.nodes().stream())
        .filter(node -> node.variableName().equals(variable))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void boundOptionalClause() {
    List<BoundMatchClause> clauses =
        clauses(
            parts(
                    "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN"
                        + " a.ID, b.ID")
                .getLast());
    assertEquals(2, clauses.size());
    assertEquals(MatchClauseType.MATCH, clauses.get(0).matchClauseType());
    assertTrue(clauses.get(0).predicate().isEmpty());
    BoundMatchClause optional = clauses.get(1);
    assertEquals(MatchClauseType.OPTIONAL_MATCH, optional.matchClauseType());
    assertEquals("GREATER_THAN(b.ID,3)", optional.predicate().orElseThrow().render());
    assertEquals(node(clauses.get(0), "a").uniqueName(), node(optional, "a").uniqueName());
  }

  @Test
  void inlinePropertyInAnOptionalPattern() {
    BoundMatchClause optional =
        clauses(
                parts(
                        "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person {ID: 3}) WHERE"
                            + " b.ID > 1 RETURN b.ID")
                    .getLast())
            .get(1);
    BoundExpression predicate = optional.predicate().orElseThrow();
    // As for MATCH, the inline EQUALS comes first and the WHERE is ANDed after it.
    assertEquals("EQUALS(b.ID,3)", predicate.children().get(0).render());
    assertEquals("GREATER_THAN(b.ID,1)", predicate.children().get(1).render());
  }

  @Test
  void optionalVariableUsedLater() {
    List<BoundMatchClause> clauses =
        clauses(
            parts(
                    "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) MATCH"
                        + " (b)-[:knows]->(c:Person) RETURN c.ID")
                .getLast());
    assertEquals(3, clauses.size());
    assertEquals(node(clauses.get(1), "b").uniqueName(), node(clauses.get(2), "b").uniqueName());
  }

  @Test
  void unknownVariableInAnOptionalWhere() {
    String query =
        "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE z.ID = 1 RETURN a.ID";
    BinderException failure = assertThrows(BinderException.class, () -> bind(query));
    assertEquals("Binder exception: Variable z is not in scope.", failure.getMessage());
    assertEquals("z", failure.span().textOf(query));
  }

  @Test
  void optionalClauseBlocksMergingInItsPart() {
    List<BoundMatchClause> clauses =
        clauses(
            parts(
                    "MATCH (a:Person) MATCH (a)-[:knows]->(b:Person) OPTIONAL MATCH"
                        + " (b)-[:knows]->(c:Person) RETURN c.ID")
                .getLast());
    assertEquals(
        List.of(MatchClauseType.MATCH, MatchClauseType.MATCH, MatchClauseType.OPTIONAL_MATCH),
        clauses.stream().map(BoundMatchClause::matchClauseType).toList());
  }

  @Test
  void mergingInAnotherPartIsUnaffected() {
    List<NormalizedQueryPart> parts =
        parts(
            "MATCH (a:Person) MATCH (a)-[:knows]->(b:Person) WITH b OPTIONAL MATCH"
                + " (b)-[:knows]->(c:Person) RETURN c.ID");
    List<BoundMatchClause> first = clauses(parts.get(0));
    assertEquals(1, first.size());
    assertEquals(2, first.getFirst().collection().graphs().getFirst().nodes().size());
    List<BoundMatchClause> last = clauses(parts.get(1));
    assertEquals(1, last.size());
    assertEquals(MatchClauseType.OPTIONAL_MATCH, last.getFirst().matchClauseType());
  }

  @Test
  void optionalClauseKeepsItsLabels() {
    NodeExpression plain =
        node(
            clauses(parts("MATCH (a:Person)-[:studyAt]->(b) RETURN a.ID").getLast()).getFirst(),
            "b");
    NodeExpression optional =
        node(
            clauses(
                    parts("MATCH (a:Person) OPTIONAL MATCH (a)-[:studyAt]->(b) RETURN a.ID")
                        .getLast())
                .get(1),
            "b");
    assertEquals(List.of("Organisation"), plain.entries().stream().map(e -> e.name()).toList());
    // The unlabelled b keeps every node table of the benchmark catalog.
    assertEquals(
        Set.of("Comment", "Forum", "Organisation", "Person", "Place", "Post", "Tag", "Tagclass"),
        Set.copyOf(optional.entries().stream().map(e -> e.name()).toList()));
    assertEquals(8, optional.entries().size());
  }

  @Test
  void optionalVariablesAreNullable() {
    BoundRegularQuery bound =
        bind(
            "MATCH (a:Organisation) OPTIONAL MATCH (a)-[:organisationIsLocatedIn]->(b:Place)"
                + " RETURN a, b");
    List<BoundStatementResult.Column> columns = bound.statementResult().columns();
    NodeExpression a = (NodeExpression) columns.get(0).expression();
    NodeExpression b = (NodeExpression) columns.get(1).expression();
    assertFalse(columns.get(0).nullable());
    assertFalse(a.internalId().nullable());
    assertTrue(columns.get(1).nullable());
    assertTrue(b.internalId().nullable());
    BoundRegularQuery plain =
        bind("MATCH (a:Organisation)-[:organisationIsLocatedIn]->(b:Place) RETURN a, b");
    // Nullability never changes the native types.
    assertEquals(
        plain.statementResult().columns().stream().map(c -> c.name() + ":" + c.type()).toList(),
        columns.stream().map(c -> c.name() + ":" + c.type()).toList());
  }

  @Test
  void optionalNodeCarriedThroughWithStaysNullable() {
    BoundRegularQuery bound =
        bind(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WITH b MATCH"
                + " (b)-[:knows]->(c:Person) RETURN b.ID, c.ID");
    BoundMatchClause last = clauses(bound.singleQueries().getFirst().queryParts().getLast()).get(0);
    assertTrue(node(last, "b").nullable());
    assertFalse(node(last, "c").nullable());
  }

  @Test
  void optionalVariableLengthRelationship() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                bind(
                    "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows*1..2]->(b:Person) RETURN a.ID,"
                        + " b.ID"));
    assertEquals("LBJ-binder-unsupported-patterns", failure.diagnosticId());
  }

  @Test
  void optionalNamedPath() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> bind("MATCH (a:Person) OPTIONAL MATCH p = (a)-[:knows]->(b:Person) RETURN a.ID"));
    assertEquals("LBJ-binder-unsupported-patterns", failure.diagnosticId());
  }

  @Test
  void recursivePatternInAPlainMatchIsUnaffected() {
    List<BoundMatchClause> clauses =
        clauses(
            parts(
                    "MATCH (a:Person)-[:knows*1..2]->(b:Person) OPTIONAL MATCH"
                        + " (b)-[:studyAt]->(o:Organisation) RETURN a.ID, o.ID")
                .getLast());
    assertEquals(2, clauses.size());
  }

  @Test
  void handBuiltOptionalClause() {
    String text =
        "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN b.ID";
    String plainText = "MATCH (a:Person) MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN b.ID";
    RegularQuery parsed = (RegularQuery) BinderFixtures.parse(plainText);
    SingleQuery single = parsed.singleQueries().getFirst();
    List<ReadingClause> clauses = new ArrayList<>(single.readingClauses());
    MatchClause second = (MatchClause) clauses.get(1);
    clauses.set(
        1,
        new MatchClause(
            second.patternElements(),
            MatchClauseType.OPTIONAL_MATCH,
            second.where(),
            second.span()));
    RegularQuery handBuilt =
        new RegularQuery(
            List.of(
                new SingleQuery(
                    single.queryParts(), clauses, single.returnClause(), single.span())),
            List.of(),
            parsed.parameters(),
            parsed.span());
    assertEquals(
        BoundStatementRenderer.render(bind(text)),
        BoundStatementRenderer.render(bindStatement(handBuilt)));
  }
}
