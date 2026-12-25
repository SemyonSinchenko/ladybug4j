package io.github.semyonsinchenko.ladybug4j.optimizer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class OptimizerContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "optimizer",
        getClass().getClassLoader(),
        OptimizerContracts.contracts(),
        java.util.Set.of(OptimizerContracts.class),
        "io.github.semyonsinchenko.ladybug4j.optimizer",
        "io.github.semyonsinchenko.ladybug4j.optimizer.spi");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(OptimizerContracts.all());
    assertEquals(OptimizerContracts.all().size(), registry.size());
  }
}
