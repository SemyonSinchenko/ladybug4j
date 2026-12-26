package io.github.semyonsinchenko.ladybug4j.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class CommonContractsTest {

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(CommonContracts.all());
    assertEquals(CommonContracts.all().size(), registry.size());
    assertEquals("common", registry.areas().get(0));
  }
}
