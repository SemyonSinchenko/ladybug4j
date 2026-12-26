package io.github.semyonsinchenko.ladybug4j.storage.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class TransactionContractsTest {

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(TransactionContracts.all());
    assertEquals(TransactionContracts.all().size(), registry.size());
  }
}
