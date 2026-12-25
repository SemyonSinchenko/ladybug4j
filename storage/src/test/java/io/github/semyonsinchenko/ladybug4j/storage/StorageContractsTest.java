package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class StorageContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "storage",
        getClass().getClassLoader(),
        StorageContracts.all(),
        // InMemoryTables and TestSemiMasks are test-fixture entry points, not storage contracts.
        java.util.Set.of(StorageContracts.class, InMemoryTables.class, TestSemiMasks.class),
        "io.github.semyonsinchenko.ladybug4j.storage",
        "io.github.semyonsinchenko.ladybug4j.storage.spi",
        "io.github.semyonsinchenko.ladybug4j.storage.wal");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(StorageContracts.all());
    assertEquals(StorageContracts.all().size(), registry.size());
  }

  @Test
  void databaseHeaderScopePublishesTheReleaseGeometry() {
    String scope = StorageContracts.DATABASE_HEADER.supportedScope();
    assertTrue(
        scope.endsWith(
            "(49 bytes total); v0.22.1 release geometry: 4096-byte pages, 2048-slot vectors, "
                + "131072-row node groups"),
        scope);
  }
}
