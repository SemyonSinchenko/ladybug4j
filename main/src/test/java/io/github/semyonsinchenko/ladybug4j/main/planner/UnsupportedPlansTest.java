package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Unsupported plans fail before any plan is produced. */
class UnsupportedPlansTest {

  private static void assertUnsupported(String construct, Runnable planning) {
    UnsupportedFeatureException error =
        assertThrows(UnsupportedFeatureException.class, planning::run);
    assertEquals("LBJ-planner-unsupported-plans", error.diagnosticId());
    assertTrue(error.getMessage().contains(construct), error.getMessage());
  }

  @Test
  void optionalMatchIsPlanned() {
    BoundRegularQuery bound =
        (BoundRegularQuery) PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(1));
    NormalizedSingleQuery single = bound.singleQueries().getFirst();
    NormalizedQueryPart part = single.queryParts().getFirst();
    BoundMatchClause match = (BoundMatchClause) part.readingClauses().getFirst();
    BoundMatchClause optional =
        new BoundMatchClause(match.collection(), match.predicate(), MatchClauseType.OPTIONAL_MATCH);
    BoundRegularQuery rewritten =
        new BoundRegularQuery(
            List.of(
                new NormalizedSingleQuery(
                    List.of(
                        new NormalizedQueryPart(
                            List.of(optional), part.projectionBody(), Optional.empty())),
                    single.statementResult())),
            bound.statementResult(),
            bound.dependencies(),
            bound.parameterSignature(),
            bound.valueDependent());
    assertTrue(Planner.plan(rewritten).explain().contains("accumulate: OPTIONAL_"));
  }

  @Test
  void optionalMatchPlaceholder() {
    assertUnsupported(
        "optional match primary-key lookup",
        () ->
            PlannerFixtures.plan(
                "MATCH (a:Person) OPTIONAL MATCH (b:Person) WHERE b.ID = a.ID RETURN b.ID"));
  }

  @Test
  void aUnionPlansEverySingleQueryUnderAUnionAndADistinct() {
    BoundRegularQuery one =
        (BoundRegularQuery) PlannerFixtures.bind("MATCH (a:Person) RETURN a.ID");
    NormalizedSingleQuery single = one.singleQueries().getFirst();
    BoundRegularQuery union =
        new BoundRegularQuery(
            List.of(single, single),
            one.statementResult(),
            one.dependencies(),
            one.parameterSignature(),
            one.valueDependent());
    assertEquals(2, Planner.referenceGraphPlans(union).size(), "both single queries plan");
    // UNION is a distinct over a union of the planned single queries.
    var plan = Planner.plan(union);
    assertEquals(
        io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType.DISTINCT,
        plan.root().type(),
        plan.explain());
    var below = plan.root().children().getFirst();
    while (below.type()
        == io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType.FLATTEN) {
      below = below.children().getFirst();
    }
    assertEquals(
        io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType.UNION_ALL,
        below.type(),
        plan.explain());
  }

  @Test
  void countOfANodeIsStillPlanned() {
    PlannerFixtures.plan("MATCH (p:Person) RETURN COUNT(p)");
  }
}
