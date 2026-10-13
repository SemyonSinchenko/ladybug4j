package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class SupportMatrixTest {

  @Test
  void serializationIsByteIdenticalAcrossRuns() {
    SupportRegistry registry = LadybugSupportRegistry.build();
    assertEquals(SupportMatrix.toJson(registry), SupportMatrix.toJson(registry));
  }

  @Test
  void matrixListsEveryContractWithStatusScopeOwnershipAndDiagnosticId() {
    SupportRegistry registry = LadybugSupportRegistry.build();
    String json = SupportMatrix.toJson(registry);
    assertEquals(registry.size(), countOccurrences(json, "\"diagnosticId\":"));
    for (var entry : registry.entries()) {
      assertTrue(json.contains("\"area\": \"" + entry.area() + "\""), entry.diagnosticId());
      assertTrue(json.contains("\"contract\": \"" + entry.contract() + "\""), entry.diagnosticId());
      assertTrue(json.contains("\"status\": \"" + entry.status() + "\""), entry.diagnosticId());
      assertTrue(json.contains("\"diagnosticId\": \"" + entry.diagnosticId() + "\""));
      assertTrue(json.contains("\"supportedScope\": \"" + entry.supportedScope() + "\""));
      assertTrue(json.contains(entry.diagnosticId()));
    }
  }

  private static int countOccurrences(String haystack, String needle) {
    int count = 0;
    int index = 0;
    while ((index = haystack.indexOf(needle, index)) != -1) {
      count++;
      index += needle.length();
    }
    return count;
  }
}
