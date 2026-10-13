package io.github.semyonsinchenko.ladybug4j.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCodes;
import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class CatalogContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "catalog",
        getClass().getClassLoader(),
        CatalogContracts.all(),
        java.util.Set.of(CatalogContracts.class),
        "io.github.semyonsinchenko.ladybug4j.catalog");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(CatalogContracts.all());
    assertEquals(CatalogContracts.all().size(), registry.size());
  }

  @Test
  void entryKindsUseExplicitStableCodesDistinctFromOrdinals() {
    assertEquals(10, CatalogEntryKind.TABLE.stableCode());
    assertEquals(0, CatalogEntryKind.TABLE.ordinal());
    assertEquals(20, CatalogEntryKind.FUNCTION.stableCode());
    assertEquals(30, CatalogEntryKind.INDEX.stableCode());
    assertEquals(40, CatalogEntryKind.TYPE.stableCode());
    assertEquals(50, CatalogEntryKind.SEQUENCE.stableCode());
    assertEquals(60, CatalogEntryKind.MACRO.stableCode());
    assertEquals(70, CatalogEntryKind.GRAPH.stableCode());
    assertEquals(6, CatalogEntryKind.GRAPH.ordinal());
    assertEquals(CatalogEntryKind.GRAPH, StableCodes.byCode(CatalogEntryKind.class, 70));
  }
}
