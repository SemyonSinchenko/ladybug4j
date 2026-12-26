package io.github.semyonsinchenko.ladybug4j.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class ToolsContractsTest {

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(ToolsContracts.all());
    assertEquals(ToolsContracts.all().size(), registry.size());
  }
}
