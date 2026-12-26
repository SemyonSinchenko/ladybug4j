package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.ConstantEvaluator;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Variable-length binding: bounds, tables, semantics, comprehension predicates and {@code length}.
 */
class RecursiveBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery)
        Binder.bind(
            BinderFixtures.parse(query),
            TestSchemas.benchmark(),
            REGISTRY,
            TestConstants.evaluator());
  }

  private static BinderException bindError(String query) {
    return assertThrows(BinderException.class, () -> bind(query));
  }

  private static UnsupportedFeatureException bindUnsupported(String query) {
    return assertThrows(UnsupportedFeatureException.class, () -> bind(query));
  }

  /**
   * A benchmark-like {@code Person} and {@code knows} whose {@code Person} declares the
   * catalog-only {@code token POINTER}, which no node value, and so no path, may carry.
   */
  private static CatalogSnapshot tokenSnapshot() {
    CatalogSnapshot base =
        new TestCatalog()
            .node(
                "Person",
                "ID",
                TestCatalog.property("ID", LogicalTypeId.INT64),
                TestCatalog.property("firstName", LogicalTypeId.STRING),
                TestCatalog.property("token", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person")
            .build();
    return InMemoryTables.withPropertyType(
        base, "Person", "token", LogicalType.of(LogicalTypeId.POINTER));
  }

  private static UnsupportedFeatureException bindUnsupportedOnTokens(String query) {
    return assertThrows(
        UnsupportedFeatureException.class,
        () ->
            Binder.bind(
                BinderFixtures.parse(query), tokenSnapshot(), REGISTRY, TestConstants.evaluator()));
  }

  private static RelExpression recursiveRel(BoundRegularQuery query) {
    return match(query).collection().graphs().get(0).rels().get(0);
  }

  private static BoundMatchClause match(BoundRegularQuery query) {
    return (BoundMatchClause)
        query.singleQueries().get(0).queryParts().get(0).readingClauses().get(0);
  }

  private static BoundProjectionBody projection(BoundRegularQuery query) {
    return query.singleQueries().get(0).queryParts().get(0).projectionBody();
  }

  private static String column(BoundRegularQuery query, int index) {
    return query.statementResult().columns().get(index).name();
  }

  @Test
  void defaultUpperBoundIsTheMaximumDepth() {
    RecursiveInfo absent =
        recursiveRel(bind("MATCH (a:Person)-[:knows*]->(b:Person) RETURN count(*)"))
            .recursive()
            .orElseThrow();
    assertEquals(1, absent.lowerBound());
    assertEquals(30, absent.upperBound());
    RecursiveInfo openLower =
        recursiveRel(bind("MATCH (a:Person)-[:knows*2..]->(b:Person) RETURN count(*)"))
            .recursive()
            .orElseThrow();
    assertEquals(2, openLower.lowerBound());
    assertEquals(30, openLower.upperBound());
  }

  @Test
  void invertedBoundsReportNativesMessage() {
    BinderException failure =
        bindError("MATCH (a:Person)-[e:knows*3..2]->(b:Person) RETURN count(*)");
    assertEquals(
        "Binder exception: Lower bound of rel e is greater than upperBound.", failure.getMessage());
    assertEquals(
        "*3..2",
        failure.span().textOf("MATCH (a:Person)-[e:knows*3..2]->(b:Person) RETURN count(*)"));
    assertEquals(
        "Binder exception: Lower bound of rel  is greater than upperBound.",
        bindError("MATCH (a:Person)-[:knows*3..2]->(b:Person) RETURN count(*)").getMessage());
  }

  @Test
  void upperBoundAboveTheMaximumReportsNativesMessage() {
    BinderException failure =
        bindError("MATCH (a:Person)-[e:knows*1..31]->(b:Person) RETURN count(*)");
    assertEquals(
        "Binder exception: Upper bound of rel e exceeds maximum: 30.", failure.getMessage());
  }

  @Test
  void boundTextThatOverflowsThirtyTwoBitsIsAConversionFailure() {
    BinderException failure =
        bindError("MATCH (a:Person)-[e:knows*1..4294967296]->(b:Person) RETURN count(*)");
    assertEquals(
        "Conversion exception: Cast failed. Could not convert \"4294967296\" to UINT32.",
        failure.getMessage());
  }

  @Test
  void recursiveNodeTablesAreTheUnionOfTheRelationshipEndpoints() {
    RelExpression rel =
        recursiveRel(
            bind("MATCH (c:Comment)-[:replyOfComment|replyOfPost*1..3]->(m) RETURN count(*)"));
    assertEquals(
        List.of("replyOfComment", "replyOfPost"),
        rel.entries().stream().map(e -> e.name()).toList());
    List<String> nodeTables =
        rel.recursive().orElseThrow().node().entries().stream().map(e -> e.name()).toList();
    assertEquals(List.of("Comment", "Post"), nodeTables);
  }

  @Test
  void semanticsComeFromTheKeyword() {
    assertEquals(
        PathSemantic.WALK,
        recursiveRel(bind("MATCH (a:Person)-[:knows*1..2]->(b:Person) RETURN count(*)"))
            .recursive()
            .orElseThrow()
            .semantic());
    assertEquals(
        PathSemantic.TRAIL,
        recursiveRel(bind("MATCH (a:Person)-[:knows* TRAIL 1..2]->(b:Person) RETURN count(*)"))
            .recursive()
            .orElseThrow()
            .semantic());
    assertEquals(
        PathSemantic.ACYCLIC,
        recursiveRel(bind("MATCH (a:Person)-[:knows* ACYCLIC 1..2]->(b:Person) RETURN count(*)"))
            .recursive()
            .orElseThrow()
            .semantic());
  }

  @Test
  void comprehensionPredicatesSplitByVariable() {
    RecursiveInfo info =
        recursiveRel(
                bind(
                    "MATCH (p:Person)-[e:studyAt*1..2 (r, n | WHERE r.classYear > 2000"
                        + " AND n.ID > 1)]->(o:Organisation) RETURN count(*)"))
            .recursive()
            .orElseThrow();
    assertEquals("r.classYear", info.relPredicate().orElseThrow().children().get(0).render());
    assertEquals("n.ID", info.nodePredicate().orElseThrow().children().get(0).render());
  }

  @Test
  void aConjunctOverBothVariablesFailsWithNativesMessage() {
    BinderException failure =
        bindError(
            "MATCH (p:Person)-[e:studyAt*1..2 (r, n | WHERE r.classYear = n.ID)]->(o:Organisation)"
                + " RETURN count(*)");
    assertEquals(
        "Binder exception: Cannot evaluate EQUALS(r.classYear,n.ID) because it depends on both n"
            + " and r.",
        failure.getMessage());
  }

  @Test
  void outerVariablesAreNotVisibleInTheComprehension() {
    BinderException failure =
        bindError("MATCH (a:Person)-[e:knows*1..2 (r, n | WHERE a.ID > 1)]->(b) RETURN count(*)");
    assertEquals("Binder exception: Variable a is not in scope.", failure.getMessage());
  }

  @Test
  void projectionListsRestrictTheElementFields() {
    BoundRegularQuery query =
        bind(
            "MATCH (a:Person)-[e:knows*1..2 (r, n | WHERE n.ID > 1 | {r.creationDate},"
                + " {n.ID})]->(b) RETURN count(*)");
    RecursiveInfo info = recursiveRel(query).recursive().orElseThrow();
    assertEquals(List.of("ID"), names(info.nodeProperties()));
    assertEquals(List.of("creationDate"), names(info.relProperties()));
    assertEquals("_ID, _LABEL, ID", String.join(", ", fieldNames(info.nodeValueType())));
    assertEquals(
        "_SRC, _DST, _LABEL, _ID, creationDate",
        String.join(", ", fieldNames(info.relValueType())));
  }

  private static List<String> names(List<PropertyExpression> properties) {
    return properties.stream().map(PropertyExpression::propertyName).toList();
  }

  private static List<String> fieldNames(LogicalType type) {
    return ((LogicalType.StructTypeInfo) type.extraTypeInfo())
        .fields().stream().map(LogicalType.StructField::name).toList();
  }

  @Test
  void lengthOfAVariableLengthPathKeepsNativesColumnName() {
    BoundRegularQuery query =
        bind("MATCH p = (a:Person)-[:knows*1..3]->(b:Person) RETURN length(p), count(*)");
    assertEquals("+(0,._LENGTH)", column(query, 0));
    assertEquals(
        LogicalType.of(LogicalTypeId.INT64), query.statementResult().columns().get(0).type());
    assertEquals("COUNT_STAR()", projection(query).aggregateExpressions().getFirst().render());
  }

  @Test
  void lengthOfAFixedPathIsItsRelationshipCount() {
    BoundRegularQuery query = bind("MATCH p = (a:Person)-[:knows]->(b:Person) RETURN length(p)");
    assertEquals("1", column(query, 0));
    assertEquals(
        LogicalType.of(LogicalTypeId.INT64),
        projection(query).projectionExpressions().getFirst().type());
  }

  @Test
  void lengthThatNeedsAdditionBindsThroughPlus() {
    BoundRegularQuery fixedPlusRecursive =
        bind("MATCH p = (a:Person)-[:knows]->()-[e:knows*1..2]->(b:Person) RETURN length(p)");
    ScalarFunctionExpression plus =
        assertInstanceOf(
            ScalarFunctionExpression.class,
            projection(fixedPlusRecursive).projectionExpressions().get(0));
    assertEquals("+", plus.overload().name());
    assertEquals(LogicalType.INT64, plus.type());
    assertEquals("+(1,e._LENGTH)", column(fixedPlusRecursive, 0));
    BoundRegularQuery twoRecursive =
        bind(
            "MATCH p = (a:Person)-[e1:knows*1..2]->()-[e2:knows*1..2]->(b:Person)"
                + " RETURN length(p)");
    ScalarFunctionExpression outer =
        assertInstanceOf(
            ScalarFunctionExpression.class,
            projection(twoRecursive).projectionExpressions().get(0));
    ScalarFunctionExpression inner =
        assertInstanceOf(ScalarFunctionExpression.class, outer.children().get(0));
    assertEquals("+", inner.overload().name());
    assertEquals("+(+(0,e1._LENGTH),e2._LENGTH)", column(twoRecursive, 0));
  }

  @Test
  void lengthOfSomethingElseKeepsNativesFunctionMismatch() {
    BinderException failure = bindError("MATCH (a:Person) RETURN length(a.firstName)");
    assertTrue(
        failure
            .getMessage()
            .startsWith("Binder exception: Function LENGTH did not receive correct arguments:"),
        failure.getMessage());
    assertTrue(failure.getMessage().contains("Expected: (RECURSIVE_REL)"), failure.getMessage());
  }

  @Test
  void returningAPathFailsOnTheUuidProperty() {
    for (String query :
        List.of(
            "MATCH p = (a:Person)-[:knows*1..2]->(b:Person) RETURN p",
            "MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN e")) {
      UnsupportedFeatureException failure = bindUnsupportedOnTokens(query);
      assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId(), query);
      assertTrue(failure.getMessage().contains("token"), failure.getMessage());
      assertTrue(failure.getMessage().contains("POINTER"), failure.getMessage());
    }
  }

  @Test
  void pathFunctionsCheckTheValueAndCountOfAPathIsUnsupported() {
    for (String call : List.of("nodes(p)", "rels(p)")) {
      UnsupportedFeatureException failure =
          bindUnsupportedOnTokens("MATCH p = (a:Person)-[:knows*1..2]->(b:Person) RETURN " + call);
      assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId(), call);
    }
    assertEquals(
        "LBJ-binder-unsupported-types",
        bindUnsupported("MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN count(e)")
            .diagnosticId());
  }

  @Test
  void namedPathBindsAPathExpressionWithItsElements() {
    BoundRegularQuery query =
        bind("MATCH p = (a:Person)-[:knows*1..2]->(b:Person) RETURN length(p)");
    BoundExpression length = projection(query).projectionExpressions().getFirst();
    assertInstanceOf(PropertyExpression.class, length);
    RelExpression rel = recursiveRel(query);
    assertTrue(rel.isRecursive());
    assertEquals(LogicalTypeId.RECURSIVE_REL, rel.type().id());
    assertEquals(rel.recursive().orElseThrow().valueType(), rel.type());
    RecursiveInfo info = rel.recursive().orElseThrow();
    assertEquals(RecursiveInfo.LENGTH, info.length().propertyName());
    assertEquals(rel.uniqueName(), info.length().variableUniqueName());
  }

  @Test
  void whereFalseEmptiesTheRelationshipTables() {
    RelExpression rel =
        recursiveRel(
            bind("MATCH (a:Person)-[e:knows*0..1 (r, n | WHERE false)]->(b) RETURN count(*)"));
    assertTrue(rel.entries().isEmpty(), "an empty recursive pattern has no relationship tables");
  }

  @Test
  void nodeAndRelPropertiesAreComprehensionScoped() {
    RelExpression rel =
        recursiveRel(bind("MATCH (a:Person)-[e:knows*1..2]->(b:Person) RETURN count(*)"));
    assertEquals(
        List.of("a", "b"),
        List.of(
            rel.srcNodeName().replaceFirst("_[0-9]+_", ""),
            rel.dstNodeName().replaceFirst("_[0-9]+_", "")));
    NodeExpression comprehensionNode = rel.recursive().orElseThrow().node();
    assertEquals(1, comprehensionNode.entries().size(), "Person is both endpoints");
    ScalarFunctionExpression predicate =
        (ScalarFunctionExpression) rel.recursive().orElseThrow().relPredicate().orElse(null);
    assertEquals(null, predicate);
  }

  // Lead review round 1: F7, F20 and F21.

  /** A catalog with a FWD-only and a BWD-only relationship table, for the direction checks. */
  private static InMemoryTables directionTables() {
    TestCatalog schema =
        new TestCatalog()
            .node("City", "id", TestCatalog.property("id", LogicalTypeId.INT64))
            .node("State", "id", TestCatalog.property("id", LogicalTypeId.INT64))
            .rel(
                "CityIn",
                "City",
                "State",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.ONE)
            .rel(
                "StateInBack",
                "State",
                "City",
                TestCatalog.StoredDirections.BWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.ONE);
    return InMemoryTables.builder(schema)
        .column("City", "id", new Object[] {10L})
        .column("State", "id", new Object[] {20L})
        .build();
  }

  private static BinderException bindOn(InMemoryTables tables, String query) {
    return assertThrows(
        BinderException.class,
        () ->
            Binder.bind(
                BinderFixtures.parse(query),
                tables.catalog(),
                REGISTRY,
                TestConstants.evaluator()));
  }

  @Test
  void undirectedOverAForwardOnlyTableFailsWithNativesMessage() {
    try (InMemoryTables tables = directionTables()) {
      BinderException failure =
          bindOn(tables, "MATCH (a:City)-[e:CityIn*1..2]-(b:State) RETURN count(*)");
      assertEquals(
          "Binder exception: Undirected rel pattern 'e' has at least one matched rel table with"
              + " storage type 'fwd' or 'bwd'. Undirected rel patterns are only supported if every"
              + " matched rel table has storage type 'both'.",
          failure.getMessage());
    }
  }

  @Test
  void directedOverABackwardOnlyTableFailsWithNativesMessage() {
    try (InMemoryTables tables = directionTables()) {
      BinderException failure =
          bindOn(tables, "MATCH (a:State)-[e:StateInBack*1..2]->(b:City) RETURN count(*)");
      assertEquals(
          "Binder exception: Querying table matched in rel pattern 'e' with bwd-only storage"
              + " direction isn't supported.",
          failure.getMessage());
    }
  }

  /** A constant evaluator that declines every list constant, so its expression stays as bound. */
  private static final ConstantEvaluator DECLINING_EVALUATOR = (constant, pool) -> null;

  @Test
  void aConjunctWithoutEitherVariableFailsWithNativesAmbiguousMessage() {
    // The binder reports this only while its caller's constant evaluator declines to fold a list
    // constant; with the production evaluator every variable-free conjunct is folded to a boolean
    // literal (as native folds it) and ignored.
    BinderException failure =
        assertThrows(
            BinderException.class,
            () ->
                Binder.bind(
                    BinderFixtures.parse(
                        "MATCH (p:Person)-[e:studyAt*1..2 (r, n | WHERE r.classYear > 0"
                            + " AND size([1, 2]) > 0)]->(o) RETURN count(*)"),
                    TestSchemas.benchmark(),
                    REGISTRY,
                    DECLINING_EVALUATOR));
    assertTrue(
        failure
            .getMessage()
            .matches(
                "Binder exception: Cannot evaluate .* because it does not depend on n or r\\."
                    + " Treating it as a node or relationship predicate is ambiguous\\."),
        failure.getMessage());
  }

  @Test
  void invertedBoundsThatAlsoExceedTheMaximumReportTheInversionFirst() {
    BinderException failure =
        bindError("MATCH (a:Person)-[e:knows*40..35]->(b:Person) RETURN count(*)");
    assertEquals(
        "Binder exception: Lower bound of rel e is greater than upperBound.", failure.getMessage());
    BinderException maximum =
        bindError("MATCH (a:Person)-[e:knows*31]->(b:Person) RETURN count(*)");
    assertEquals(
        "Binder exception: Upper bound of rel e exceeds maximum: 30.", maximum.getMessage());
  }
}
