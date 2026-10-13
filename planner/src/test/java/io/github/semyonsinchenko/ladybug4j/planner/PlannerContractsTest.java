package io.github.semyonsinchenko.ladybug4j.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class PlannerContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "planner",
        getClass().getClassLoader(),
        PlannerContracts.all(),
        java.util.Set.of(PlannerContracts.class),
        "io.github.semyonsinchenko.ladybug4j.planner");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(PlannerContracts.all());
    assertEquals(PlannerContracts.all().size(), registry.size());
  }
}
