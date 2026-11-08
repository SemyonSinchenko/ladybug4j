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
  void everyUnimplementedEvaluatorFamilyIsAPlaceholder() {
    long placeholders =
        ExpressionContracts.all().stream()
            .filter(entry -> entry.status() == SupportStatus.PLACEHOLDER)
            .count();
    // Literal, reference, function, node/rel pattern, path, lambda parameter and list lambda are
    // implemented; only case stays a placeholder.
    assertEquals(EvaluatorFamily.values().length - 7, placeholders);
  }
}
