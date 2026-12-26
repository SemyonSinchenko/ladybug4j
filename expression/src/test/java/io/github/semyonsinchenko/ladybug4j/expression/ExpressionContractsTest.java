package io.github.semyonsinchenko.ladybug4j.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class ExpressionContractsTest {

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
    assertEquals(8, EvaluatorFamily.values().length);
    assertEquals(0, placeholders);
  }
}
