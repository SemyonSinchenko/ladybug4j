package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class MainContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "main",
        getClass().getClassLoader(),
        MainContracts.contracts(),
        // Test-support types in the scanned packages: test sources, never production contracts.
        java.util.Set.of(
            MainContracts.class,
            TestDatabases.class,
            QueryResults.class,
            CompileThreadLeakExtension.class,
            io.github.semyonsinchenko.ladybug4j.main.client.NestedTestStreams.class),
        "io.github.semyonsinchenko.ladybug4j.main",
        "io.github.semyonsinchenko.ladybug4j.main.client");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(MainContracts.all());
    assertEquals(MainContracts.all().size(), registry.size());
  }
}
