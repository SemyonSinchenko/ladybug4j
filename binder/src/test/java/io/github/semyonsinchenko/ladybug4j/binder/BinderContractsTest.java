package io.github.semyonsinchenko.ladybug4j.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class BinderContractsTest {

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(BinderContracts.all());
    assertEquals(BinderContracts.all().size(), registry.size());
  }
}
