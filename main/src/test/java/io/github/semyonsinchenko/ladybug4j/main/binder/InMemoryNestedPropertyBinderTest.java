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
  void aListOfAScanOnlyLeafIsStillRejectedByTheBinder() {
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
            LogicalType.list(LogicalType.of(LogicalTypeId.INT32)));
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
}
