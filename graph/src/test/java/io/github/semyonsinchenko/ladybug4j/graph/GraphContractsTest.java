package io.github.semyonsinchenko.ladybug4j.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class GraphContractsTest {

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(GraphContracts.all());
    assertEquals(GraphContracts.all().size(), registry.size());
  }
}
