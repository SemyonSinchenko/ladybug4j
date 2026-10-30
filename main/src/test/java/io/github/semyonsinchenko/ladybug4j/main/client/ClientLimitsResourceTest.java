package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The published client-limits resource that launchers read from the jar before a JVM starts. */
class ClientLimitsResourceTest {

  private static final String RESOURCE = "io/github/semyonsinchenko/ladybug4j/main/client-limits";

  @Test
  void resourceMatchesTheContract() throws IOException {
    Map<String, String> limits = read();
    assertEquals(
        Map.of(
            "min-memory-budget-bytes", "67108864",
            "default-memory-percent-of-physical", "80"),
        limits);
    assertEquals(
        Limits.MIN_MEMORY_BUDGET_BYTES, Long.parseLong(limits.get("min-memory-budget-bytes")));
    assertEquals(
        Limits.DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL,
        Integer.parseInt(limits.get("default-memory-percent-of-physical")));
  }

  private static Map<String, String> read() throws IOException {
    try (InputStream in =
        ClientLimitsResourceTest.class.getClassLoader().getResourceAsStream(RESOURCE)) {
      assertNotNull(in, RESOURCE + " is missing");
      Map<String, String> limits = new LinkedHashMap<>();
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        if (line.isBlank()) {
          continue;
        }
        int equals = line.indexOf('=');
        limits.put(line.substring(0, equals), line.substring(equals + 1));
      }
      return limits;
    }
  }
}
