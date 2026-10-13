package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
        java.util.Set.of(StorageContracts.class),
        "io.github.semyonsinchenko.ladybug4j.storage",
        "io.github.semyonsinchenko.ladybug4j.storage.wal");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(StorageContracts.all());
    assertEquals(StorageContracts.all().size(), registry.size());
  }
}
