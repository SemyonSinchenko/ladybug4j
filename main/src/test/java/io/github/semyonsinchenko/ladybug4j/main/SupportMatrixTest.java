package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BinderContracts;
import io.github.semyonsinchenko.ladybug4j.common.CommonContracts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

  @Test
  void committedMatrixEqualsTheGeneratorOutput() throws IOException {
    String committed = Files.readString(Path.of("../support-matrix.json"), StandardCharsets.UTF_8);
    assertEquals(
        SupportMatrix.toJson(LadybugSupportRegistry.build()),
        committed,
        "support-matrix.json is stale; regenerate it with ./gradlew :main:writeSupportMatrix");
  }

  @Test
  void committedMatrixHasOneTypeRowPerLogicalTypeInNativeCodeOrder() throws IOException {
    String json = Files.readString(Path.of("../support-matrix.json"), StandardCharsets.UTF_8);
    int start = json.indexOf("\"types\": [");
    assertTrue(start > 0, "support-matrix.json has no types array");
    String types = json.substring(start);
    assertEquals(LogicalTypeId.values().length, countOccurrences(types, "\"nativeCode\":"));
    int previousIndex = -1;
    int previousCode = -1;
    for (LogicalTypeId type : LogicalTypeId.values()) {
      int index = types.indexOf("\"name\": \"" + type.name() + "\",");
      assertTrue(index > 0, type.name());
      if (type.nativeCode() > previousCode) {
        assertTrue(index > previousIndex, type.name() + " is ordered by native code");
      }
      previousIndex = index;
      previousCode = type.nativeCode();
    }
    assertTrue(
        types.contains(
            """
                  "name": "DATE",
                  "nativeCode": 34,
                  "physicalType": "INT32",
                  "width": 4,
                  "alignment": 1,
                  "arrowFormat": "DATE_DAY",
                  "support": "QUERY",
                  "status": "IMPLEMENTED",
                  "since": "19",
                  "scope": "bound, evaluated, and returned within the Q1 subset"
            """),
        types);
    assertTrue(
        types.contains(
            """
                  "name": "DECIMAL",
                  "nativeCode": 41,
                  "physicalType": null,
                  "width": null,
                  "alignment": null,
                  "arrowFormat": "DECIMAL",
                  "support": "CATALOG",
                  "status": "PARTIAL",
                  "since": "06",
            """),
        types);
    assertTrue(
        types.contains(
            """
                  "name": "STRING",
                  "nativeCode": 50,
                  "physicalType": "STRING",
                  "width": "variable",
                  "alignment": 1,
            """),
        types);
  }

  /**
   * Published scope sentences that name the query types are prose over the contract table; they
   * must list exactly its QUERY rows.
   */
  @Test
  void scopeSentencesNameExactlyTheQueryTypes() {
    Set<LogicalTypeId> query = EnumSet.noneOf(LogicalTypeId.class);
    for (LogicalTypeId type : LogicalTypeId.values()) {
      if (type.support() == TypeSupport.QUERY) {
        query.add(type);
      }
    }
    for (SupportEntry entry : List.of(BinderContracts.BINDER, CommonContracts.LOGICAL_TYPE)) {
      Set<LogicalTypeId> named = EnumSet.noneOf(LogicalTypeId.class);
      Matcher token = Pattern.compile("\\b[A-Z][A-Z0-9_]+\\b").matcher(entry.supportedScope());
      while (token.find()) {
        for (LogicalTypeId type : LogicalTypeId.values()) {
          if (type.name().equals(token.group())) {
            named.add(type);
          }
        }
      }
      assertEquals(query, named, entry.diagnosticId());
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
