package io.github.semyonsinchenko.ladybug4j.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class CommonContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "common",
        getClass().getClassLoader(),
        CommonContracts.all(),
        java.util.Set.of(CommonContracts.class),
        "io.github.semyonsinchenko.ladybug4j.common.contract",
        "io.github.semyonsinchenko.ladybug4j.common.support",
        "io.github.semyonsinchenko.ladybug4j.common.compat",
        "io.github.semyonsinchenko.ladybug4j.common.compat.ser",
        "io.github.semyonsinchenko.ladybug4j.common.memory",
        "io.github.semyonsinchenko.ladybug4j.common.spill",
        "io.github.semyonsinchenko.ladybug4j.common.vector",
        "io.github.semyonsinchenko.ladybug4j.common.types");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(CommonContracts.all());
    assertEquals(CommonContracts.all().size(), registry.size());
    assertEquals("common", registry.areas().get(0));
  }
}
