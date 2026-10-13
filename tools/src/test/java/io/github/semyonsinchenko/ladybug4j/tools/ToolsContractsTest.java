package io.github.semyonsinchenko.ladybug4j.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class ToolsContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "tools",
        getClass().getClassLoader(),
        ToolsContracts.all(),
        java.util.Set.of(ToolsContracts.class),
        "io.github.semyonsinchenko.ladybug4j.tools");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(ToolsContracts.all());
    assertEquals(ToolsContracts.all().size(), registry.size());
  }
}
