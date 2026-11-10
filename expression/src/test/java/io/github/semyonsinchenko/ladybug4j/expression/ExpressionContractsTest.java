package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus;
import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class ExpressionContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "expression",
        getClass().getClassLoader(),
        ExpressionContracts.all(),
        java.util.Set.of(ExpressionContracts.class),
        "io.github.semyonsinchenko.ladybug4j.expression");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(ExpressionContracts.all());
    assertEquals(ExpressionContracts.all().size(), registry.size());
  }

  @Test
  void everyEvaluatorFamilyIsImplemented() {
    long placeholders =
        ExpressionContracts.all().stream()
            .filter(entry -> entry.status() == SupportStatus.PLACEHOLDER)
            .count();
    // Change 119 implements the last placeholder family, CASE_ELSE.
    assertEquals(8, EvaluatorFamily.values().length);
    assertEquals(0, placeholders);
  }
}
