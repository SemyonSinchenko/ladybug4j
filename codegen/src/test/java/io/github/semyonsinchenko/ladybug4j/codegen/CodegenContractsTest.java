package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class CodegenContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "codegen",
        getClass().getClassLoader(),
        CodegenContracts.all(),
        // The species test fixture shares the package only to reach the package-private policy.
        java.util.Set.of(CodegenContracts.class, CodegenBackends.class),
        "io.github.semyonsinchenko.ladybug4j.codegen",
        "io.github.semyonsinchenko.ladybug4j.codegen.runtime");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(CodegenContracts.all());
    assertEquals(CodegenContracts.all().size(), registry.size());
  }
}
