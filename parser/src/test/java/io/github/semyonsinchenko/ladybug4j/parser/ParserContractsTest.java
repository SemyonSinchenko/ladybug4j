package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCodes;
import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class ParserContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "parser",
        getClass().getClassLoader(),
        ParserContracts.all(),
        java.util.Set.of(ParserContracts.class),
        "io.github.semyonsinchenko.ladybug4j.parser");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(ParserContracts.all());
    assertEquals(ParserContracts.all().size(), registry.size());
  }

  @Test
  void statementCategoriesUseExplicitStableCodes() {
    assertEquals(StatementCategory.SUPPORTED, StableCodes.byCode(StatementCategory.class, 1));
    assertEquals(StatementCategory.BROAD_GQL, StableCodes.byCode(StatementCategory.class, 3));
  }
}
