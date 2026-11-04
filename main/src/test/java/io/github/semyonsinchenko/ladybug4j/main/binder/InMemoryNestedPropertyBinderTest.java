package io.github.semyonsinchenko.ladybug4j.main.binder;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 108 "Query support remains deferred": a nested property of an in-memory table, which the
 * source can scan, still fails every query use with the binder's unsupported-type diagnostic.
 */
class InMemoryNestedPropertyBinderTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  @Test
  void aScannableInMemoryNestedPropertyIsStillRejectedByTheBinder() {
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
      Binder.bind(BinderFixtures.parse("MATCH (t:T) RETURN t.id"), tables.catalog(), REGISTRY);
      for (String query :
          List.of(
              "MATCH (t:T) RETURN t.l",
              "MATCH (t:T) WHERE t.l IS NOT NULL RETURN t.id",
              "MATCH (t:T) RETURN t.id ORDER BY t.l")) {
        UnsupportedFeatureException failure =
            assertThrows(
                UnsupportedFeatureException.class,
                () -> Binder.bind(BinderFixtures.parse(query), tables.catalog(), REGISTRY),
                query);
        assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId(), query);
        assertTrue(
            failure.getMessage().contains("property t.l of nested type"), failure.getMessage());
      }
    }
  }
}
