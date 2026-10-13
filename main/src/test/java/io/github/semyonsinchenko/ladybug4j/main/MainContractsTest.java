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
        MainContracts.all(),
        java.util.Set.of(MainContracts.class),
        "io.github.semyonsinchenko.ladybug4j.main");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(MainContracts.all());
    assertEquals(MainContracts.all().size(), registry.size());
  }
}
