package io.github.semyonsinchenko.ladybug4j.main.binder;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 109 "List query support uses the same vectors": a query-admitted list property of an
 * in-memory table binds with its complete type; ordering by it stays the native binder error, and a
 * list of a scan-only leaf stays unsupported.
 */
class InMemoryNestedPropertyBinderTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  @Test
  void aQueryAdmittedInMemoryListPropertyBindsWithItsCompleteType() {
    CatalogSnapshot catalog =
        InMemoryTables.withPropertyType(
            new TestCatalog()
                .node(
                    "T",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("l", LogicalTypeId.STRING))
                .build(),
            "T",
            "l",
            LogicalType.list(LogicalType.INT64));
    try (InMemoryTables tables =
        InMemoryTables.builder(catalog)
            .column("T", "id", 1L, 2L)
            .column("T", "l", list(1L, 2L), list())
            .build()) {
      assertEquals(list(1L, 2L), tables.value("T", "l", 0));
      for (String query :
          List.of(
              "MATCH (t:T) RETURN t.l",
              "MATCH (t:T) WHERE t.l IS NOT NULL RETURN t.id",
              "MATCH (t:T) RETURN size(t.l), t.l[1], 1 IN t.l")) {
        Binder.bind(
            BinderFixtures.parse(query), tables.catalog(), REGISTRY, TestConstants.evaluator());
      }
      BinderException order =
          assertThrows(
              BinderException.class,
              () ->
                  Binder.bind(
                      BinderFixtures.parse("MATCH (t:T) RETURN t.id ORDER BY t.l"),
                      tables.catalog(),
                      REGISTRY,
                      TestConstants.evaluator()));
      assertTrue(order.getMessage().contains("Cannot order by t.l"), order.getMessage());
    }
  }

  @Test
  void aListOfANonQueryLeafIsStillRejectedByTheBinder() {
    CatalogSnapshot catalog =
        InMemoryTables.withPropertyType(
            new TestCatalog()
                .node(
                    "T",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("s", LogicalTypeId.STRING))
                .build(),
            "T",
            "s",
            LogicalType.list(LogicalType.of(LogicalTypeId.UUID)));
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                Binder.bind(
                    BinderFixtures.parse("MATCH (t:T) RETURN t.s"),
                    catalog,
                    REGISTRY,
                    TestConstants.evaluator()));
    assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("property t.s of nested type"), failure.getMessage());
  }

  @Test
  void structAndMapProjectionsFollowTheCompleteSchema() {
    LogicalType structInt64 =
        LogicalType.struct(List.of(new LogicalType.StructField("a", LogicalType.INT64)));
    // INTERVAL is a catalog type that queries do not take.
    LogicalType structWide =
        LogicalType.struct(
            List.of(new LogicalType.StructField("a", LogicalType.of(LogicalTypeId.INTERVAL))));
    CatalogSnapshot catalog =
        InMemoryTables.withPropertyType(
            new TestCatalog()
                .node(
                    "T",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("s", LogicalTypeId.STRING))
                .build(),
            "T",
            "s",
            structInt64);
    // A query-admitted STRUCT binds with its complete type, also as an implicit grouping key.
    for (String query :
        List.of(
            "MATCH (t:T) RETURN t.s",
            "MATCH (t:T) RETURN count(*), t.s",
            "MATCH (t:T) RETURN DISTINCT t.s")) {
      Binder.bind(BinderFixtures.parse(query), catalog, REGISTRY, TestConstants.evaluator());
    }

    // A STRUCT with a leaf queries cannot take fails at its first use, before planning.
    CatalogSnapshot unsupported =
        InMemoryTables.withPropertyType(
            new TestCatalog()
                .node(
                    "T",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("s", LogicalTypeId.STRING))
                .build(),
            "T",
            "s",
            structWide);
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                Binder.bind(
                    BinderFixtures.parse("MATCH (t:T) RETURN t.s"),
                    unsupported,
                    REGISTRY,
                    TestConstants.evaluator()));
    assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("property t.s of nested type"), failure.getMessage());

    // The same shape as a MAP value is rejected identically.
    CatalogSnapshot mapWide =
        InMemoryTables.withPropertyType(
            new TestCatalog()
                .node(
                    "T",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("s", LogicalTypeId.STRING))
                .build(),
            "T",
            "s",
            LogicalType.map(LogicalType.STRING, LogicalType.of(LogicalTypeId.INTERVAL)));
    assertEquals(
        "LBJ-binder-unsupported-types",
        assertThrows(
                UnsupportedFeatureException.class,
                () ->
                    Binder.bind(
                        BinderFixtures.parse("MATCH (t:T) RETURN t.s"),
                        mapWide,
                        REGISTRY,
                        TestConstants.evaluator()))
            .diagnosticId());
  }

  /**
   * A stored UNION column of 129 members: the table's catalog declaration opens and its properties
   * resolve, but projecting the column fails at binding with the stable diagnostic naming the
   * member count, before anything is planned or allocated.
   */
  @Test
  void aStoredUnionOverTheMemberLimitFailsAtBindingNamingTheCount() {
    List<LogicalType.StructField> members = new java.util.ArrayList<>();
    for (int i = 0; i < 129; i++) {
      members.add(new LogicalType.StructField("m" + i, LogicalType.INT64));
    }
    LogicalType wide = LogicalType.union(members);
    CatalogSnapshot catalog =
        InMemoryTables.withPropertyType(
            new TestCatalog()
                .node(
                    "T",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("u", LogicalTypeId.STRING))
                .build(),
            "T",
            "u",
            wide);
    Binder.bind(
        BinderFixtures.parse("MATCH (t:T) RETURN t.id"),
        catalog,
        REGISTRY,
        TestConstants.evaluator());
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                Binder.bind(
                    BinderFixtures.parse("MATCH (t:T) RETURN t.u"),
                    catalog,
                    REGISTRY,
                    TestConstants.evaluator()));
    assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("129"), failure.getMessage());
  }

  @Test
  void aStructOverAnUnsupportedUnionMemberFailsAsAGroupingKey() {
    LogicalType union =
        LogicalType.union(
            List.of(
                new LogicalType.StructField("a", LogicalType.INT64),
                new LogicalType.StructField("b", LogicalType.of(LogicalTypeId.UUID))));
    CatalogSnapshot catalog =
        InMemoryTables.withPropertyType(
            new TestCatalog()
                .node(
                    "T",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("u", LogicalTypeId.STRING))
                .build(),
            "T",
            "u",
            union);
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                Binder.bind(
                    BinderFixtures.parse("MATCH (t:T) RETURN count(*), t.u"),
                    catalog,
                    REGISTRY,
                    TestConstants.evaluator()));
    assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId());
  }

  @Test
  void orderByOverAQueryAdmittedStructKeepsNativesMessage() {
    LogicalType struct =
        LogicalType.struct(List.of(new LogicalType.StructField("a", LogicalType.INT64)));
    CatalogSnapshot catalog =
        InMemoryTables.withPropertyType(
            new TestCatalog()
                .node(
                    "T",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("s", LogicalTypeId.STRING))
                .build(),
            "T",
            "s",
            struct);
    BinderException failure =
        assertThrows(
            BinderException.class,
            () ->
                Binder.bind(
                    BinderFixtures.parse("MATCH (t:T) RETURN t.id ORDER BY t.s"),
                    catalog,
                    REGISTRY,
                    TestConstants.evaluator()));
    assertTrue(failure.getMessage().contains("Cannot order by t.s"), failure.getMessage());
    assertTrue(failure.getMessage().contains("Order by STRUCT"), failure.getMessage());
  }
}
